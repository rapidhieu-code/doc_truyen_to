package com.example.doctotruyen

import android.content.Context
import android.net.Uri
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.util.zip.ZipInputStream

object DocxReader {
    fun readText(context: Context, uri: Uri): String {
        val name = context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex("_display_name")
            if (idx >= 0 && c.moveToFirst()) c.getString(idx) else ""
        } ?: ""

        context.contentResolver.openInputStream(uri)?.use { input ->
            return if (name.lowercase().endsWith(".docx")) {
                extractDocxText(input)
            } else {
                input.bufferedReader().readText()
            }
        }
        return ""
    }

    private fun extractDocxText(input: InputStream): String {
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (entry.name == "word/document.xml") {
                    return parseDocumentXml(zip)
                }
                entry = zip.nextEntry
            }
        }
        return ""
    }

    private fun parseDocumentXml(stream: InputStream): String {
        val factory = XmlPullParserFactory.newInstance()
        val parser = factory.newPullParser()
        parser.setInput(stream, "UTF-8")

        val sb = StringBuilder()
        val para = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "t") {
                        para.append(parser.nextText())
                    }
                }
                XmlPullParser.END_TAG -> {
                    if (parser.name == "p") {
                        val line = para.toString().trim()
                        if (line.isNotEmpty()) {
                            if (sb.isNotEmpty()) sb.append("\n\n")
                            sb.append(line)
                        }
                        para.setLength(0)
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString()
    }
}
