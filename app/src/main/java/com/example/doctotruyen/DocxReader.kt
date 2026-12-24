package com.example.doctotruyen

import android.content.Context
import android.net.Uri
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.Charset
import java.util.zip.ZipInputStream

object DocxReader {
    data class ReadResult(
        val title: String,
        val text: String,
        val note: String? = null
    )

    fun readDocument(context: Context, uri: Uri, displayName: String?): Result<ReadResult> {
        return runCatching {
            val name = displayName?.trim().orEmpty().ifBlank { "Tai_lieu" }
            val lower = name.lowercase()

            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readAllBytes() }
                ?: error("Không mở được tệp từ bộ nhớ")

            if (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()) {
                val text = parseDocxBytes(bytes)
                return@runCatching ReadResult(title = name, text = text)
            }

            if (lower.endsWith(".txt")) {
                val text = bytes.toString(Charsets.UTF_8).trim()
                return@runCatching ReadResult(
                    title = name,
                    text = text.ifBlank { error("Tệp .txt rỗng") }
                )
            }

            // Fallback cho .doc đời cũ (CFB/OLE2 hoặc nhị phân)
            val fallbackText = extractLegacyDocFallback(bytes)
            if (fallbackText.length >= 40) {
                ReadResult(
                    title = name,
                    text = fallbackText,
                    note = "Đọc chế độ tương thích .doc (nếu thiếu dấu/bảng, hãy lưu .docx)"
                )
            } else {
                error("File .doc này dùng định dạng nén/mã hóa cũ. Hãy mở bằng Word/WPS rồi lưu thành .docx hoặc bấm Dán.")
            }
        }
    }

    private fun parseDocxBytes(bytes: ByteArray): String {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && entry.name.endsWith(".xml")) {
                    entries[entry.name] = zip.readAllBytes()
                }
                entry = zip.nextEntry
            }
        }

        val mainXml = entries["word/document.xml"]
            ?: error("Không tìm thấy word/document.xml trong tệp .docx")

        val mainText = parseWordXml(mainXml)
        return mainText.ifBlank { error("Tệp .docx không có nội dung văn bản") }
    }

    private fun parseWordXml(xmlBytes: ByteArray): String {
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(xmlBytes.inputStream(), "UTF-8")

        val sb = StringBuilder()
        val para = StringBuilder()
        var event = parser.eventType

        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    if (parser.name == "p") para.clear()
                }
                XmlPullParser.TEXT -> {
                    if (parser.depth >= 3) para.append(parser.text)
                }
                XmlPullParser.END_TAG -> {
                    when (parser.name) {
                        "br", "tab" -> para.append(' ')
                        "p" -> {
                            val line = para.toString().replace(Regex("\\s+"), " ").trim()
                            if (line.isNotEmpty()) {
                                if (sb.isNotEmpty()) sb.append("\n\n")
                                sb.append(line)
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return sb.toString()
    }

    private fun extractLegacyDocFallback(bytes: ByteArray): String {
        // 1. Thử bóc chuỗi UTF-16LE (phổ biến trong WordDocument stream)
        val utf16 = extractRuns(bytes, step = 2, charset = Charsets.UTF_16LE)
        if (utf16.length >= 60) return utf16

        // 2. Fallback CP1252 / Latin-1
        val cp1252 = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)
        return extractRuns(bytes, step = 1, charset = cp1252)
    }

    private fun extractRuns(bytes: ByteArray, step: Int, charset: Charset): String {
        val buf = ByteArrayOutputStream()
        val lines = mutableListOf<String>()
        var i = 0
        while (i + step <= bytes.size) {
            val ch = if (step == 2) {
                val lo = bytes[i].toInt() and 0xFF
                val hi = bytes[i + 1].toInt() and 0xFF
                ((hi shl 8) or lo).toChar()
            } else {
                (bytes[i].toInt() and 0xFF).toChar()
            }

            if (ch == '\r' || ch == '\n') {
                flushRun(buf, charset, lines)
            } else if (ch.code >= 0x20 && ch.code != 0x7F && ch.code != 0xFFFD) {
                if (step == 2) {
                    buf.write(bytes[i].toInt())
                    buf.write(bytes[i + 1].toInt())
                } else {
                    buf.write(bytes[i].toInt())
                }
            } else {
                flushRun(buf, charset, lines)
            }
            i += step
        }
        flushRun(buf, charset, lines)
        return lines.joinToString("\n\n").trim()
    }

    private fun flushRun(buf: ByteArrayOutputStream, charset: Charset, lines: MutableList<String>) {
        if (buf.size() == 0) return
        val s = buf.toString(charset.name()).replace(Regex("\\s+"), " ").trim()
        buf.reset()
        // Lọc bỏ đoạn rác đầu file OLE/metadata
        if (s.length >= 24 && !s.startsWith("Root Entry") && !s.contains("Microsoft Word")) {
            lines.add(s)
        }
    }
}
