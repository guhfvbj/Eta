package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.memory.openviking.OpenVikingCaptureSanitizer
import io.github.mangi.eta.agent.model.catalog.AgentToolGroups
import io.github.mangi.eta.agent.proactive.ProactiveFenceParser
import io.github.mangi.eta.agent.tool.personal.ObsidianVaultTool
import io.github.mangi.eta.agent.tool.personal.TopBatteryAppsParser
import io.github.mangi.eta.agent.web.AgentWebTools
import io.github.mangi.eta.data.repository.AgentStateFilesStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidRegexSafetyTest {
    @Test
    fun storedRegexesUseExplicitLiteralDelimiters() {
        val owners = listOf(
            ProactiveReadOnlyGate::class.java, ObsidianVaultTool::class.java,
            TopBatteryAppsParser::class.java, ProactiveFenceParser::class.java,
            AgentToolGroups::class.java, OpenVikingCaptureSanitizer::class.java,
            AgentWebTools::class.java, AgentStateFilesStore::class.java,
        )
        owners.forEach { owner ->
            val patterns = storedRegexes(owner)
            assertTrue("${owner.simpleName} must contribute its production regexes", patterns.isNotEmpty())
            patterns.forEach { (name, regex) ->
                assertNull("${owner.simpleName}.$name: ${regex.pattern}", firstUnescapedDelimiter(regex.pattern))
            }
        }
    }

    @Test
    fun strictCheckRejectsJvmToleratedDelimiters() {
        listOf("""\{\{action}}""", """\[ ]""", """before{after""", """abc{2,3}}""").forEach {
            assertNotNull(it, firstUnescapedDelimiter(it))
        }
        listOf(
            """\{\{action\}\}""", """\[ \]""", """[^{}\]]{2,}""", """[a-z]{1,4}""",
            """\p{L}{3}""", """\Q{]}\E""",
        ).forEach {
            assertNull(it, firstUnescapedDelimiter(it))
        }
    }

    @Test
    fun escapedDelimitersStillMatchPatrolInput() {
        val source = "/data/local/tmp/eta/check"
        val wrapper = ProactiveReadOnlyGate.queryWrapper("sh $source query '{{action}}'")
        assertEquals(source, wrapper?.path)
        assertEquals("sh $source query {{action}}", wrapper?.template)

        val todos = storedRegexes(ObsidianVaultTool::class.java).getValue("todo")
        assertEquals("Read chapter", todos.matchEntire("  - [ ] Read chapter")?.groupValues?.get(1))
        assertNull(todos.matchEntire("- [x] Read chapter"))
        assertEquals(true to "", ProactiveFenceParser.splitQuiet("**[quiet]**"))
        val battery = checkNotNull(TopBatteryAppsParser.parse(
            "Estimated power use (mAh):\nUID u0a393: 20 fg: 3", 1,
        ) { emptyList() })
        assertEquals(10393, battery.items.single().getInt("uid"))
    }

    private fun storedRegexes(owner: Class<*>): Map<String, Regex> = owner.declaredFields
        .filter { it.type == Regex::class.java }
        .associate { field ->
            field.isAccessible = true
            field.name to (field.get(null) as Regex)
        }

    /** 检测 JVM 可能容忍的裸定界符。字符类、量词、Unicode 属性和显式引用按各自语法跳过。 */
    private fun firstUnescapedDelimiter(pattern: String): Int? {
        var index = 0
        var classDepth = 0
        while (index < pattern.length) {
            when (pattern[index]) {
                '\\' -> {
                    val escaped = pattern.getOrNull(index + 1)
                    if (escaped == 'Q') {
                        val end = pattern.indexOf("\\E", index + 2)
                        index = if (end < 0) pattern.length else end + 2
                    } else if (escaped != null && escaped in "pPxN" && pattern.getOrNull(index + 2) == '{') {
                        val end = pattern.indexOf('}', index + 3)
                        if (end < 0) return index
                        index = end + 1
                    } else {
                        index += 2
                    }
                    continue
                }
                '[' -> classDepth++
                ']' -> {
                    if (classDepth == 0) return index
                    classDepth--
                }
                '{' -> if (classDepth == 0) {
                    val end = quantifierEnd(pattern, index + 1) ?: return index
                    index = end + 1
                    continue
                }
                '}' -> if (classDepth == 0) return index
            }
            index++
        }
        return null
    }

    private fun quantifierEnd(pattern: String, start: Int): Int? {
        var end = start
        while (end < pattern.length && pattern[end] in '0'..'9') end++
        if (end == start) return null
        if (pattern.getOrNull(end) == ',') {
            end++
            while (end < pattern.length && pattern[end] in '0'..'9') end++
        }
        return end.takeIf { pattern.getOrNull(it) == '}' }
    }
}
