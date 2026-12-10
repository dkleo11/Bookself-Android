package com.leo.bookself.services

import org.junit.Test

class DebugNotesTest {
    @Test
    fun dump() {
        val html = "<html><body><div id=\"big\"><p>甲</p><p>乙</p></div></body></html>"
        println("extract=" + EpubParser.extractNoteText(html, "big"))
        val docFactory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
        val f = docFactory.apply { isNamespaceAware = true }
        val doc = f.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.ByteArrayInputStream(html.toByteArray())))
        val all = doc.getElementsByTagNameNS("*", "*")
        println("elements(all) = ${all.length}")
        for (i in 0 until all.length) {
            val el = all.item(i) as org.w3c.dom.Element
            println("  ${el.tagName} id=${el.getAttribute("id")} text=${el.textContent?.trim()}")
        }
    }
}
