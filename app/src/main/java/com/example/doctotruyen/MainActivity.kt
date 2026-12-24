package com.example.doctotruyen

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var tts: TextToSpeech
    private var ttsReady = false
    private var isPlaying = false

    private var docId = "sample"
    private var docTitle = "Truyện mẫu"
    private var fullText = "Cuối cùng bọn họ cũng nguyện ý đề ra một phương pháp.\n\nĐương nhiên việc làm này sẽ làm cho các vị tán tu bất mãn."
    private var wordRanges = listOf<IntRange>()
    private var currentWordIndex = 0

    private lateinit var tvTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvReader: TextView
    private lateinit var btnPlay: Button
    private lateinit var btnOpen: Button

    private val openDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val text = DocxReader.readText(this, uri).trim()
        if (text.isNotEmpty()) {
            stopReading(save = false)
            docId = uri.toString()
            docTitle = uri.lastPathSegment ?: "Tài liệu"
            fullText = text
            currentWordIndex = 0
            buildWordRanges()
            renderHighlight()
            saveHistoryItem()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvTitle = findViewById(R.id.tvTitle)
        tvStatus = findViewById(R.id.tvStatus)
        tvReader = findViewById(R.id.tvReader)
        btnPlay = findViewById(R.id.btnPlay)
        btnOpen = findViewById(R.id.btnOpen)

        tts = TextToSpeech(this, this)

        loadLastState()
        buildWordRanges()
        renderHighlight()

        btnOpen.setOnClickListener {
            openDocLauncher.launch(arrayOf(
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "text/plain",
                "*/*"
            ))
        }

        btnPlay.setOnClickListener {
            if (isPlaying) stopReading(save = true)
            else startReadingFrom(currentWordIndex)
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts.language = Locale("vi", "VN")
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                    runOnUiThread {
                        val absStart = (utteranceId?.toIntOrNull() ?: 0) + start
                        val idx = wordRanges.indexOfFirst { absStart in it }
                        if (idx >= 0) {
                            currentWordIndex = idx
                            renderHighlight()
                        }
                    }
                }
                override fun onDone(utteranceId: String?) {
                    runOnUiThread { stopReading(save = true) }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    runOnUiThread { stopReading(save = true) }
                }
            })
        }
    }

    private fun buildWordRanges() {
        val list = mutableListOf<IntRange>()
        val regex = Regex("\\S+")
        regex.findAll(fullText).forEach { list.add(it.range) }
        wordRanges = list
    }

    private fun renderHighlight() {
        tvTitle.text = docTitle
        tvStatus.text = "Từ \${currentWordIndex + 1} / \${wordRanges.size.coerceAtLeast(1)}"
        val span = SpannableString(fullText)
        if (wordRanges.isNotEmpty()) {
            val r = wordRanges[currentWordIndex.coerceIn(0, wordRanges.lastIndex)]
            span.setSpan(BackgroundColorSpan(0xFFF4D06F.toInt()), r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            span.setSpan(ForegroundColorSpan(0xFF111317.toInt()), r.first, r.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        tvReader.text = span
    }

    private fun startReadingFrom(index: Int) {
        if (!ttsReady || wordRanges.isEmpty()) return
        val startOffset = wordRanges[index.coerceIn(0, wordRanges.lastIndex)].first
        val slice = fullText.substring(startOffset)
        isPlaying = true
        btnPlay.text = "Tạm dừng"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        tts.speak(slice, TextToSpeech.QUEUE_FLUSH, null, startOffset.toString())
    }

    private fun stopReading(save: Boolean) {
        isPlaying = false
        btnPlay.text = "Phát"
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (ttsReady) tts.stop()
        if (save) saveHistoryItem()
    }

    private fun saveHistoryItem() {
        val prefs = getSharedPreferences("doc_reader_prefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("last_id", docId)
            .putString("last_title", docTitle)
            .putString("last_text", fullText.take(200_000))
            .putInt("last_word", currentWordIndex)
            .apply()

        val arr = JSONArray(prefs.getString("history_20", "[]"))
        val next = JSONArray()
        val obj = JSONObject().apply {
            put("id", docId)
            put("title", docTitle)
            put("word", currentWordIndex)
            put("total", wordRanges.size)
        }
        next.put(obj)
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            if (item.optString("id") != docId && next.length() < 20) {
                next.put(item)
            }
        }
        prefs.edit().putString("history_20", next.toString()).apply()
    }

    private fun loadLastState() {
        val prefs = getSharedPreferences("doc_reader_prefs", Context.MODE_PRIVATE)
        docId = prefs.getString("last_id", docId) ?: docId
        docTitle = prefs.getString("last_title", docTitle) ?: docTitle
        fullText = prefs.getString("last_text", fullText) ?: fullText
        currentWordIndex = prefs.getInt("last_word", 0)
    }

    override fun onPause() {
        super.onPause()
        stopReading(save = true)
    }

    override fun onDestroy() {
        stopReading(save = true)
        if (ttsReady) tts.shutdown()
        super.onDestroy()
    }
}
