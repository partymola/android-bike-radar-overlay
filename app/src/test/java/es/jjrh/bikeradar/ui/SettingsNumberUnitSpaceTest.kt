// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * In every `strings*.xml`, in each locale, no digit or `%d` or `%s` placeholder
 * is separated by an ordinary space from a unit listed in [unit], or from an
 * "of", "de" or "z" and a second number. A number written as a word, and a unit
 * not listed, are not checked. The source files are read, so that `&#160;` can
 * be told from a space.
 */
class SettingsNumberUnitSpaceTest {

    /** A digit, or a number placeholder. */
    private val number = """(?:\d|%(?:\d\$)?[ds])"""

    // A lone "%" followed by a digit, "d" or "s" opens a placeholder instead.
    private val unit = """(?:m|cm|km|km/h|m/s|s|h|min|ms|dB|kB|KB|MB|GB|%%|%(?![\dds])|""" +
        """metres?|meters?|seconds?|minutes?|hours?|""" +
        """metros?|segundos?|minutos?|horas?|""" +
        """metr(?:y|ów|ach)?|sekund(?:y|ę|ach)?|minut(?:y|ę|ach)?|godzin(?:y|ach|ę)?)"""

    private val broken = listOf(
        Regex("""$number $unit(?![\p{L}])"""),
        // "3 of 4" reads as one figure, so neither of its spaces may break.
        Regex("""$number(?: (?:of|de|z)[ \u00a0]|\u00a0(?:of|de|z) )$number""", RegexOption.IGNORE_CASE),
    )

    @Test
    fun noNumberCanBreakFromItsUnit() {
        val found = mutableListOf<String>()
        var read = 0
        for (locale in listOf("values", "values-es", "values-pl")) {
            val files = File("src/main/res/$locale").listFiles { file -> file.name.startsWith("strings") }!!
            for (file in files.sorted()) {
                val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
                for (tag in listOf("string", "item")) {
                    val nodes = document.getElementsByTagName(tag)
                    for (i in 0 until nodes.length) {
                        val element = nodes.item(i) as Element
                        val name = if (tag == "item") (element.parentNode as Element).getAttribute("name") else element.getAttribute("name")
                        // As Android reads it: runs of ASCII white space are one space.
                        val text = element.textContent.replace(Regex("""[ \t\r\n]+"""), " ")
                        read++
                        broken.flatMap { it.findAll(text).toList() }.forEach { found += "$locale/$name: \"${it.value}\"" }
                    }
                }
            }
        }
        assertEquals("", found.distinct().joinToString("\n"))
        assertEquals("the files were read", true, read > 600)
    }
}
