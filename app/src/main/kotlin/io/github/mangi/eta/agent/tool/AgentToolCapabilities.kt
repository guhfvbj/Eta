package io.github.mangi.eta.agent.tool

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AccessibilityProtectionClient
import io.github.mangi.eta.agent.appfunctions.AppFunctionNativeBridge
import io.github.mangi.eta.agent.appfunctions.AppFunctionsTool
import io.github.mangi.eta.agent.device.AgentNotificationHistoryService
import io.github.mangi.eta.agent.device.RootAccessState
import io.github.mangi.eta.agent.device.RootAccess
import java.util.Locale
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.device.SystemStateControls
import io.github.mangi.eta.agent.tool.personal.AgentPersonalContextTools

/** 每轮冻结的运行条件；不包含用户开关，也不触发授权请求。 */
@Serializable
internal data class AgentToolCapabilities(
    val rootAvailable: Boolean,
    @Transient val rootState: RootAccessState? = null,
    val lsposedAvailable: Boolean = false,
    val accessibilityAvailable: Boolean = true,
    val accessibilityRecoveryAvailable: Boolean = false,
    val notificationsAllowed: Boolean = true,
    val usageAllowed: Boolean = true,
    val locationAllowed: Boolean = true,
    val colorOs: Boolean = true,
    val calendarReadable: Boolean = true,
    val calendarWritable: Boolean = true,
    val flashlightAvailable: Boolean = true,
    val hotspotAvailable: Boolean = true,
    val nfcAvailable: Boolean = true,
    val nightLightAvailable: Boolean = true,
    val appFunctionsSdkSupported: Boolean = true,
    val appFunctionsNativeReady: Boolean = false,
    /** `null` 表示测试/未扫描默认态；空列表表示本机实测无支持 AppFunctions 的应用（模型目录隐藏以保零开销）。 */
    val appFunctionProviders: List<String>? = null,
) {
    val appFunctionsAvailable: Boolean
        get() = appFunctionsSdkSupported && (rootAvailable || appFunctionsNativeReady)

    fun unavailableCode(name: String): String? {
        AgentConsolidatedTools.find(name)?.let { spec ->
            val codes = spec.members.map { unavailableCode(it.legacyName) }
            if (codes.any { it == null }) return null
            return codes.firstOrNull { it in PERMISSION_UNAVAILABLE_CODES }
                ?: codes.firstOrNull { it == "ROOT_REQUIRED" }
                ?: codes.firstOrNull()
        }
        if (name in setOf("get_flashlight", "set_flashlight") && !flashlightAvailable) return "DEVICE_UNSUPPORTED"
        if (name in setOf("get_hotspot", "set_hotspot") && !hotspotAvailable) return "DEVICE_UNSUPPORTED"
        if (name == AppFunctionsTool.TOOL_NAME) {
            if (!appFunctionsSdkSupported) return "DEVICE_UNSUPPORTED"
            if (!rootAvailable && !appFunctionsNativeReady) return "ROOT_REQUIRED"
            if (appFunctionProviders != null && appFunctionProviders.isEmpty()) return "NO_APP_FUNCTION_PROVIDERS"
            return null
        }
        val requirement = AgentToolRequirements.find(name) ?: return "UNKNOWN_TOOL"
        if (requirement.rootRequirement == RootRequirement.REQUIRED && !rootAvailable) return "ROOT_REQUIRED"
        if (requirement.lsposedRequirement == LsposedRequirement.REQUIRED && !lsposedAvailable) return "LSPOSED_REQUIRED"
        if (requirement.colorOs && !colorOs) return "DEVICE_UNSUPPORTED"
        if (requirement.accessibility && !accessibilityAvailable && !accessibilityRecoveryAvailable) {
            return "ACCESSIBILITY_UNAVAILABLE"
        }
        return when (requirement.systemAccess) {
            ToolSystemAccess.CALENDAR_READ -> if (rootAvailable || calendarReadable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.CALENDAR_WRITE -> if (rootAvailable || calendarWritable) null else "CALENDAR_PERMISSION_REQUIRED"
            ToolSystemAccess.NONE -> null
            ToolSystemAccess.NOTIFICATIONS -> if (notificationsAllowed ||
                (rootAvailable && (name == "recent_notifications" ||
                    (name == "search_personal_orders" && colorOs)))
            ) null else "NOTIFICATION_ACCESS_REQUIRED"
            ToolSystemAccess.USAGE -> if (usageAllowed) null else "APP_USAGE_ACCESS_REQUIRED"
            ToolSystemAccess.LOCATION -> if (locationAllowed) null else "LOCATION_PERMISSION_REQUIRED"
        }
    }

    /** 带参数的精确可用性复核：归并工具按具体判别器检查对应子动作，非法判别器留给执行器返回 INVALID_ARGUMENT。 */
    fun unavailableCode(name: String, arguments: JSONObject): String? {
        if (AgentConsolidatedTools.find(name) != null) {
            return when (val resolved = AgentConsolidatedTools.resolve(name, arguments)) {
                is AgentConsolidatedTools.Resolution.Matched -> unavailableCode(resolved.legacyName)
                is AgentConsolidatedTools.Resolution.InvalidSelector -> null
            }
        }
        return unavailableCode(name)
    }

    fun project(tools: JSONArray): JSONArray {
        val rootProjected = AgentToolRequirements.project(tools, rootAvailable)
        return JSONArray().also { visible ->
            for (index in 0 until rootProjected.length()) {
                val tool = rootProjected.getJSONObject(index)
                val name = tool.getJSONObject("function").getString("name")
                val projectedTool = if (AgentConsolidatedTools.find(name) != null) {
                    AgentConsolidatedTools.filterTool(tool) { member ->
                        unavailableCode(member.legacyName) == null
                    } ?: continue
                } else {
                    if (unavailableCode(name) != null) continue
                    tool
                }
                narrowSwitchTargetsIfNeeded(projectedTool.getJSONObject("function"), name)
                narrowContentMatchIfNeeded(projectedTool.getJSONObject("function"), name)
                enrichAppFunctionsDescriptionIfNeeded(projectedTool.getJSONObject("function"), name)
                visible.put(projectedTool)
            }
        }
    }

    private fun narrowSwitchTargetsIfNeeded(function: JSONObject, name: String) {
        if (nfcAvailable && nightLightAvailable) return
        val propertyKey = when (name) {
            "get_device_state", "set_device_state", "device_control" -> "target"
            "device_info" -> "switch_target"
            else -> return
        }
        val target = function.optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.optJSONObject(propertyKey)
            ?: return
        target.put(
            "enum",
            JSONArray(
                SystemStateControls.targets.filterNot {
                    it == "nfc" && !nfcAvailable || it == "night_light" && !nightLightAvailable
                },
            ),
        )
    }

    private fun narrowContentMatchIfNeeded(function: JSONObject, name: String) {
        if (colorOs) return
        if (name !in setOf("search_media", "search_files", "personal_search")) return
        val matchProp = function.optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.optJSONObject("match")
            ?: return
        matchProp.put("enum", JSONArray().put("name"))
    }

    private fun enrichAppFunctionsDescriptionIfNeeded(function: JSONObject, name: String) {
        val providers = appFunctionProviders
        if (name != AppFunctionsTool.TOOL_NAME || providers.isNullOrEmpty()) return
        val preview = buildString {
            providers.take(MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS).forEachIndexed { index, pkg ->
                if (index > 0) append("、")
                append(pkg)
            }
            if (providers.size > MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS) {
                append(" 等 ").append(providers.size).append(" 个应用")
            }
        }
        val base = function.optString("description")
        function.put("description", "$base 已检测应用：$preview。")
    }

    companion object {
        private const val MAX_DESCRIPTION_APP_FUNCTION_PROVIDERS = 8
        private val PERMISSION_UNAVAILABLE_CODES = setOf(
            "NOTIFICATION_ACCESS_REQUIRED",
            "APP_USAGE_ACCESS_REQUIRED",
            "LOCATION_PERMISSION_REQUIRED",
            "CALENDAR_PERMISSION_REQUIRED",
        )
        private data class HardwareKey(val packageManager: Int, val resources: Int, val manufacturer: String, val sdk: Int)
        private data class HardwareFeatures(
            val colorOs: Boolean,
            val flashlight: Boolean,
            val hotspot: Boolean,
            val nfc: Boolean,
            val nightLight: Boolean,
        )
        private var hardwareCache: Pair<HardwareKey, HardwareFeatures>? = null

        /** 不持有 Context；不同 PackageManager / Resources（含 Robolectric sandbox）分别探测。 */
        @Synchronized
        private fun hardware(context: Context): HardwareFeatures {
            val manager = context.packageManager
            val resources = context.resources
            val key = HardwareKey(System.identityHashCode(manager), System.identityHashCode(resources),
                Build.MANUFACTURER, Build.VERSION.SDK_INT)
            hardwareCache?.takeIf { it.first == key }?.let { return it.second }
            return HardwareFeatures(
                colorOs = isColorOsDevice(),
                flashlight = manager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH),
                hotspot = Build.VERSION.SDK_INT >= 36,
                nfc = manager.hasSystemFeature(PackageManager.FEATURE_NFC),
                nightLight = resources.getIdentifier("config_nightDisplayAvailable", "bool", "android")
                    .let { it != 0 && resources.getBoolean(it) },
            ).also { hardwareCache = key to it }
        }

        fun isColorOsDevice(): Boolean = Build.MANUFACTURER.lowercase(Locale.ROOT) in
            setOf("oppo", "oneplus", "realme")

        fun capture(context: Context): AgentToolCapabilities {
            val root = RootAccess.state.value
            val hardware = hardware(context)
            return AgentToolCapabilities(
                rootAvailable = root.isGranted,
                rootState = root,
                lsposedAvailable = EtaApp.serviceInstance != null,
                accessibilityAvailable = AgentAccessibilityService.isAvailable(),
                accessibilityRecoveryAvailable = EtaApp.serviceInstance != null &&
                    AccessibilityProtectionClient.isEnabled(context),
                notificationsAllowed = AgentNotificationHistoryService.isEnabled(context),
                usageAllowed = AgentPersonalContextTools.hasUsageAccess(context),
                locationAllowed = context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED &&
                    (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED),
                colorOs = hardware.colorOs,
                calendarReadable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, false),
                calendarWritable = io.github.mangi.eta.agent.device.CalendarPermissions.granted(context, true),
                flashlightAvailable = hardware.flashlight,
                hotspotAvailable = hardware.hotspot,
                nfcAvailable = hardware.nfc,
                nightLightAvailable = hardware.nightLight,
                appFunctionsSdkSupported = Build.VERSION.SDK_INT >= 36,
                appFunctionsNativeReady = AppFunctionNativeBridge.isNativeReady(context),
                appFunctionProviders = if (Build.VERSION.SDK_INT >= 36) {
                    AppFunctionNativeBridge.listInstalledProviderPackages(context)
                } else {
                    emptyList()
                },
            )
        }
    }
}

/** 单次 run 共享；调用频率不变，仅合并短时间内的权限/能力探测。 */
internal class AgentToolCapabilitiesCache(
    private val capture: () -> AgentToolCapabilities,
    private val rootGranted: () -> Boolean = { RootAccess.state.value.isGranted },
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val ttlMs: Long = 2_000,
) : () -> AgentToolCapabilities {
    private var snapshot: AgentToolCapabilities? = null
    private var capturedAt = 0L

    @Synchronized
    override fun invoke(): AgentToolCapabilities {
        val time = now()
        snapshot?.takeIf { it.rootAvailable == rootGranted() && time - capturedAt in 0 until ttlMs }
            ?.let { return it }
        return capture().also {
            snapshot = it
            capturedAt = time
        }
    }

    @Synchronized
    fun invalidate() {
        snapshot = null
    }
}
