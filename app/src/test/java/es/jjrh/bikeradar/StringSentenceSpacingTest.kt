// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 JJ del Rio
// Additional terms (GPLv3 section 7): additional-terms.txt in Bike Radar
package es.jjrh.bikeradar

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** No string in any language runs two sentences together. */
class StringSentenceSpacingTest {

    /** A sentence's end, then a capital opening a word. An all-capital name after
     *  a stop, as in a permission's, is not one. A quote may carry the backslash
     *  the resource file escapes it with. */
    private val runTogether =
        Regex("""(?:[\p{Ll}\d%)\]"'”“»’]\.|[!?])(?:\\?["'”»’)])?[¿¡]?\p{Lu}(?=[\p{Ll}\s])""")

    @Test
    fun theCheckCatchesEveryWayASentenceEnds() {
        val joined = listOf(
            "the car.Then",
            "up to 40.Then",
            "at 50%.Then",
            "(the radar).Then",
            "[the radar].Then",
            """tap \"Stop\".Then""",
            "tap 'Stop'.Then",
            "tap “Stop”.Then",
            "toca «Parar».Otro",
            "tap ‘Stop’.Then",
            """It says \"stop.\"Then""",
            "it stops (at once.)Then",
            "Really!Then",
            "Really?Then",
            "¿Seguro?¿Otra vez",
        )
        assertEquals(emptyList<String>(), joined.filterNot { runTogether.containsMatchIn(it) })

        val apart = listOf("the car. Then", "Really? Then", "1.5 m", "android.permission.WAKE_LOCK", """one.\nTwo""")
        assertEquals(emptyList<String>(), apart.filter { runTogether.containsMatchIn(it) })
    }

    @Test
    fun everySentenceIsFollowedByASpace() {
        val files = File("src/main/res").listFiles { dir -> dir.name.startsWith("values") }!!
            .flatMap { dir -> dir.listFiles { file -> file.name.startsWith("strings") }.orEmpty().toList() }
        assertEquals(listOf("values", "values-es", "values-pl"), files.map { it.parentFile!!.name }.distinct().sorted())

        val found = files.flatMap { file ->
            val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
            listOf("string", "item").flatMap { tag ->
                val nodes = document.getElementsByTagName(tag)
                (0 until nodes.length).flatMap { i ->
                    val element = nodes.item(i) as Element
                    val name = element.getAttribute("name").ifEmpty { (element.parentNode as Element).getAttribute("name") }
                    runTogether.findAll(element.textContent).map { "${file.parentFile!!.name}: $name: ${it.value}" }.toList()
                }
            }
        }

        assertEquals(emptyList<String>(), found.sorted())
    }
}
