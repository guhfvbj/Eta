package io.github.mangi.eta.agent.remote

import android.util.Xml
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.media.MAX_SCREEN_IMAGE_BYTES
import io.github.mangi.eta.agent.model.AgentScreenObservationContract
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.ObservationReferencePolicy
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser

internal data class RemoteFrame(
    val runId: String,
    val width: Int,
    val height: Int,
    val screenshot: Boolean,
    val window: String,
    val capturedAt: Long,
    val id: String = UUID.randomUUID().toString(),
    val centers: List<Pair<Int, Int>> = emptyList(),
) {
    fun requireFresh(args: JSONObject, owner: String, now: Long) {
        if (owner != runId || now - capturedAt !in 0L..60_000L ||
            ObservationReferencePolicy.validate(id, args.optString("observation_id")) != ObservationReferencePolicy.Status.MATCH
        ) throw RemoteFailure("STALE_OBSERVATION")
    }

    fun input(args: JSONObject, owner: String, now: Long): String {
        requireFresh(args, owner, now)
        fun coordinate(key: String, size: Int): Int {
            val n = args.integer(key)
            return when (args.optString("coordinate_space")) {
                "normalized" -> {
                    require(n in 0..999)
                    n * (size - 1) / 999
                }
                "screenshot", "screen" -> {
                    require(screenshot || args.optString("coordinate_space") == "screen")
                    require(n in 0 until size)
                    n
                }
                else -> throw RemoteFailure("INVALID_ARGUMENT")
            }
        }
        fun point(suffix: String = "") = "${coordinate("x$suffix", width)} ${coordinate("y$suffix", height)}"
        fun element(): String {
            val (x, y) = centers.getOrNull(args.integer("index")) ?: throw RemoteFailure("INVALID_ARGUMENT")
            require(x in 0 until width && y in 0 until height)
            return "$x $y"
        }
        fun duration(default: Int) = args.integer("duration_ms", default).also { require(it in 50..5000) }
        val input = when (args.optString("action")) {
            "tap" -> "tap ${point()}"
            "tap_element" -> "tap ${element()}"
            "long_press" -> "swipe ${point()} ${point()} ${duration(600)}"
            "long_press_element" -> element().let { "swipe $it $it ${duration(600)}" }
            "swipe" -> "swipe ${point("1")} ${point("2")} ${duration(350)}"
            "press_key" -> {
                val key = args.optString("button")
                require(key in buttons)
                "keyevent KEYCODE_$key"
            }
            "type_text" -> {
                val text = args.get("text") as? String ?: throw RemoteFailure("INVALID_ARGUMENT")
                require(text.length in 1..256 && text.all { it in ' '..'~' } && "%s" !in text)
                "text " + shellQuote(text.replace(" ", "%s"))
            }
            else -> throw RemoteFailure("INVALID_ARGUMENT")
        }
        return "/system/bin/input $input"
    }

    companion object {
        val buttons = listOf("HOME", "BACK", "APP_SWITCH", "ENTER", "DEL", "TAB", "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT")
    }
}

internal fun JSONObject.integer(key: String, default: Int? = null): Int {
    if (!has(key) && default != null) return default
    val number = opt(key) as? Number ?: throw RemoteFailure("INVALID_ARGUMENT")
    return number.toInt().also { require(number.toDouble() == it.toDouble()) }
}

internal fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"

internal object RemoteScreen {
    private const val WINDOW = "dumpsys window displays | grep -E 'init=.*cur=|mCurrentFocus=|mFocusedApp='"
    private val currentSize = Regex("""\bcur=(\d+)x(\d+)""")
    private val bounds = Regex("""\[(\d+),(\d+)]\[(\d+),(\d+)]""")
    private const val TREE = """umask 077
        f=$(mktemp /data/local/tmp/eta-remote.XXXXXXXX) || exit 1
        trap 'rm -f "${'$'}f"' EXIT
        timeout 9 uiautomator dump --compressed "${'$'}f" >/dev/null && cat "${'$'}f"
    """

    suspend fun window(link: RemoteConnection): String =
        link.execute(WINDOW, 4096).checked().decodeToString().trim().ifBlank { throw RemoteFailure("NO_DISPLAY") }

    suspend fun observe(
        endpoint: RemoteEndpoint,
        link: RemoteConnection,
        args: JSONObject,
        runId: String,
        vision: Boolean,
        result: JSONObject,
        now: () -> Long,
    ): AgentModelClient.ToolResult {
        endpoint.observed(null)
        val options = AgentScreenObservationContract.resolve(args)
        require(options.includeScreenshot || options.includeUiTree)
        if (options.includeScreenshot && !vision && !options.includeUiTree) throw RemoteFailure("VISION_REQUIRED")
        val before = window(link)
        val size = currentSize.find(before)?.groupValues
        val count = options.maxNodes.coerceIn(1, AgentScreenObservationContract.MAX_MAX_NODES)
        val nodes = if (options.includeUiTree) {
            val xml = link.execute(TREE, 1024 * 1024)
            if (xml.exit == 0 && !xml.stdoutTruncated) {
                runCatching { parseNodes(xml.stdout, count) }.getOrDefault(JSONArray())
            } else JSONArray()
        } else JSONArray()
        val image = if (vision && (options.includeScreenshot || nodes.length() == 0)) {
            val bytes = link.execute("/system/bin/screencap -p", MAX_SCREEN_IMAGE_BYTES).checked()
            AgentImageCodec.fromScreenBytes(bytes, "remote_screen").also {
                if (it.width == null || it.height == null || it.mimeType != "image/png") throw RemoteFailure("INVALID_SCREENSHOT")
            }
        } else null
        if (image == null && nodes.length() == 0) throw RemoteFailure("NO_OBSERVATION")
        val width = image?.width ?: size?.get(1)?.toIntOrNull() ?: throw RemoteFailure("NO_DISPLAY")
        val height = image?.height ?: size?.get(2)?.toIntOrNull() ?: throw RemoteFailure("NO_DISPLAY")
        require(width in 1..32768 && height in 1..32768)
        if (window(link) != before) throw RemoteFailure("SCREEN_CHANGED")
        // Keep just the coordinates for this observation, never the UI strings or screenshot.
        val centers = List(nodes.length()) { index ->
            val center = nodes.getJSONObject(index).getJSONArray("center")
            center.getInt(0) to center.getInt(1)
        }
        val frame = RemoteFrame(runId, width, height, image != null, before, now(), centers = centers)
        endpoint.observed(frame)
        result.put("ok", true).put("observation_id", frame.id)
            .put("screen_width", width).put("screen_height", height)
            .put("ui_nodes", nodes).put("screenshot", image != null)
        return AgentModelClient.ToolResult(result.toString(), listOfNotNull(image))
    }

    fun parseNodes(xml: ByteArray, limit: Int): JSONArray {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
        parser.setInput(xml.inputStream(), "UTF-8")
        fun attr(name: String) = parser.getAttributeValue(null, name).orEmpty().take(160)
        val nodes = JSONArray()
        while (nodes.length() < limit && parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG || parser.name != "node") continue
            if (attr("password") == "true") continue
            val text = attr("text")
            val description = attr("content-desc")
            val clickable = attr("clickable") == "true"
            if (!clickable && text.isBlank() && description.isBlank() && attr("scrollable") != "true") continue
            val points = bounds.matchEntire(attr("bounds"))?.groupValues?.drop(1)?.map(String::toInt) ?: continue
            val (left, top, right, bottom) = points
            if (left >= right || top >= bottom || right > 32768 || bottom > 32768) continue
            nodes.put(JSONObject().put("index", nodes.length()).put("text", text).put("description", description)
                .put("package", attr("package")).put("clickable", clickable)
                .put("bounds", JSONArray(points)).put("center", JSONArray(listOf((left + right) / 2, (top + bottom) / 2))))
        }
        return nodes
    }
}
