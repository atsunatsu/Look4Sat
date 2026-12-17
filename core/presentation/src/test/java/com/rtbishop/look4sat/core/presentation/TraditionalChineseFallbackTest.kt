/*
 * Look4Sat. Amateur radio satellite tracker and pass predictor.
 * Copyright (C) 2019-2026 Arty Bishop and contributors.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.rtbishop.look4sat.core.presentation

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/** Keeps the independent Traditional Chinese resources complete and packaged for zh-Hant. */
class TraditionalChineseFallbackTest {

    private val simplified = stringEntries("src/main/res/values-zh")
    private val traditional = stringEntries("src/main/res/values-b+zh+Hant")
    private val conventionPlugin = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "build-logic/convention/src/main/java/com/rtbishop/look4sat/convention/PluginSetupUtils.kt") }
        .first { it.isFile }

    @Test
    fun `hant has the same resource keys and formatting arguments without copying the text`() {
        assertTrue("values-zh looks empty or unparsable", simplified.size > 400)
        assertEquals("keys missing from zh-Hant", emptyList<String>(), (simplified.keys - traditional.keys).sorted())
        assertEquals("extra keys in zh-Hant", emptyList<String>(), (traditional.keys - simplified.keys).sorted())
        val tokenPattern = Regex("""%(?:\d+\$)?[-#+ 0,(<]*\d*(?:\.\d+)?[A-Za-z%]|\{[A-Za-z0-9_]+\}""")
        fun tokens(value: String) = tokenPattern.findAll(value).map { it.value }.sorted().toList()
        val differences = simplified.keys.filter { tokens(simplified.getValue(it)) != tokens(traditional.getValue(it)) }.sorted()
        assertEquals("format placeholders differ across Chinese locales", emptyList<String>(), differences)
        assertFalse("zh-Hant should not be a copy of zh-Hans", simplified == traditional)
    }

    @Test
    fun `traditional locales survive the locale filter`() {
        assertTrue("convention plugin not found: ${conventionPlugin.absolutePath}", conventionPlugin.isFile)
        // Comments may mention either spelling, so only the code lines are inspected.
        val filters = conventionPlugin.readLines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        val traditionalLocales = listOf("zh-rTW", "zh-rHK", "zh-rMO")
        val dropped = traditionalLocales.filterNot { filters.contains("\"$it\"") }
        assertEquals(
            "localeFilters must list the Traditional locales, otherwise aapt2 strips" +
                " values-b+zh+Hant from the APK and Traditional devices get English",
            emptyList<String>(),
            dropped
        )
        // aapt2 rejects the script spelling, so it must not creep back into the filter.
        assertTrue("localeFilters must use the aapt2 'zh-rTW' spelling, not 'zh-Hant'", !filters.contains("\"zh-Hant\""))
    }

    private fun stringEntries(path: String): Map<String, String> {
        val dir = File(path)
        assertTrue("resource directory not found: ${dir.absolutePath}", dir.isDirectory)
        val documentBuilder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        return buildMap {
            dir.listFiles { file -> file.isFile && file.extension == "xml" }.orEmpty().forEach { file ->
                val nodes = documentBuilder.parse(file).getElementsByTagName("string")
                for (i in 0 until nodes.length) {
                    val element = nodes.item(i) as Element
                    val key = element.getAttribute("name")
                    check(put(key, element.textContent.trim()) == null) { "Duplicate resource $key in ${dir.name}" }
                }
            }
        }
    }
}
