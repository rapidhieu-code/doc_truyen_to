package com.example.doctotruyen

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.example.doctotruyen.databinding.ActivityMainBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private data class HistoryItem(
        val title: String,
        val text: String,
        val wordIndex: Int,
        val timestamp: Long
    )

    private lateinit var binding: ActivityMainBinding
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var currentTitle = "Truyện mẫu — Đọc To"
    private var fullText = ""
    private val wordRanges = mutableListOf<IntRange>()
    private var currentWordIndex = 0
    private var isPlaying = false

    private var speechRate = 1.0f
    private var keepScreenOn = false
    private var selectedVoiceName: String? = null
    private val availableVoices = mutableListOf<android.speech.tts.Voice>()

    private val history = mutableListOf<HistoryItem>()

    private val pickDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            loadFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadPrefsAndHistory()
        tts = TextToSpeech(this, this)

        bindEvents()
        if (fullText.isBlank()) {
            loadSampleStory()
        } else {
            rebuildWordsAndRender(currentWordIndex, scrollToWord = false)
        }
        updateWakeLockUi()
        updateHistoryBadge()
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            binding.tvStatus.text = "TTS chưa sẵn sàng (code=$status)"
            return
        }
        ttsReady = true

        val engine = tts
        val viLocale = Locale("vi", "VN")
        val langResult = engine?.isLanguageAvailable(viLocale) ?: TextToSpeech.LANG_MISSING_DATA
        if (langResult >= TextToSpeech.LANG_AVAILABLE) {
            engine?.language = viLocale
        } else {
            engine?.language = Locale.getDefault()
        }

        availableVoices.clear()
        engine?.voices?.let { voices ->
            val sorted = voices
                .filter { !it.features.contains("notInstalled") }
                .sortedWith(
                    compareBy<android.speech.tts.Voice> { if (it.locale.language == "vi") 0 else 1 }
                        .thenBy { if (it.isNetworkConnectionRequired) 1 else 0 }
                        .thenBy { it.name }
                )
            availableVoices.addAll(sorted)
        }

        selectedVoiceName?.let { savedName ->
            availableVoices.firstOrNull { it.name == savedName }?.let { voice ->
                runCatching { engine?.voice = voice }.onFailure {
                    selectedVoiceName = null
                }
            }
        }
        engine?.setSpeechRate(speechRate)

        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                runOnUiThread {
                    val idx = wordRanges.indexOfFirst { start in it || (it.first in start until end) }
                    if (idx >= 0) {
                        currentWordIndex = idx
                        renderHighlight(scrollToWord = true)
                        updateStatusText(if (isPlaying) "Đang đọc" else "Đã dừng")
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                runOnUiThread {
                    if (isPlaying) {
                        val nextIdx = currentWordIndex + 1
                        if (nextIdx < wordRanges.size) {
                            currentWordIndex = nextIdx
                            speakFrom(currentWordIndex)
                        } else {
                            stopPlayback(resetToStart = true)
                        }
                    }
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                runOnUiThread {
                    stopPlayback(resetToStart = false)
                    binding.tvStatus.text = "Lỗi phát giọng đọc TTS"
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                runOnUiThread {
                    stopPlayback(resetToStart = false)
                    binding.tvStatus.text = "Lỗi TTS (mã $errorCode) — thử đổi giọng Offline"
                }
            }
        })
    }

    private fun bindEvents() {
        binding.btnOpen.setOnClickListener {
            pickDocLauncher.launch(
                arrayOf(
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/msword",
                    "text/plain",
                    "*/*"
                )
            )
        }

        binding.btnPaste.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            if (clip.isBlank()) {
                Toast.makeText(this, "Clipboard đang trống", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            stopPlayback(resetToStart = false)
            currentTitle = "Văn bản đã dán"
            fullText = clip
            rebuildWordsAndRender(0, scrollToWord = false)
            saveHistoryEntry()
        }

        binding.btnHistory.setOnClickListener {
            showHistoryDialog()
        }

        binding.btnPlayPause.setOnClickListener {
            if (isPlaying) {
                stopPlayback(resetToStart = false)
            } else {
                startPlayback()
            }
        }

        binding.btnStop.setOnClickListener {
            stopPlayback(resetToStart = true)
        }

        binding.btnPrev.setOnClickListener {
            if (wordRanges.isEmpty()) return@setOnClickListener
            val wasPlaying = isPlaying
            stopPlayback(resetToStart = false)
            currentWordIndex = (currentWordIndex - 15).coerceAtLeast(0)
            renderHighlight(scrollToWord = true)
            updateStatusText("Đã dừng")
            if (wasPlaying) startPlayback()
        }

        binding.btnNext.setOnClickListener {
            if (wordRanges.isEmpty()) return@setOnClickListener
            val wasPlaying = isPlaying
            stopPlayback(resetToStart = false)
            currentWordIndex = (currentWordIndex + 15).coerceAtMost(wordRanges.lastIndex)
            renderHighlight(scrollToWord = true)
            updateStatusText("Đã dừng")
            if (wasPlaying) startPlayback()
        }

        binding.btnSettings.setOnClickListener {
            showSettingsDialog()
        }
    }

    private fun loadFromUri(uri: Uri) {
        val displayName = queryDisplayName(uri)
        DocxReader.readDocument(this, uri, displayName)
            .onSuccess { res ->
                stopPlayback(resetToStart = false)
                currentTitle = res.title
                fullText = res.text
                rebuildWordsAndRender(0, scrollToWord = false)
                saveHistoryEntry()
                res.note?.let { Toast.makeText(this, it, Toast.LENGTH_LONG).show() }
            }
            .onFailure { err ->
                binding.tvStatus.text = "Lỗi mở tệp: ${err.message}"
                Toast.makeText(this, err.message ?: "Không mở được tệp", Toast.LENGTH_LONG).show()
            }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }

    private fun loadSampleStory() {
        currentTitle = "Truyện mẫu — Đọc To"
        fullText = """
            Cuối cùng bọn họ cũng nguyện ý đề ra một phương pháp là đồng ý cung cấp một số lệnh bài cho các tông phái. Chỉ cần có lệnh bài này thì khi đến các khe hở không gian ở Trụy Ma cốc sẽ được đi vào.

            Đương nhiên việc làm này sẽ làm cho các vị tán tu bất mãn. Vì vậy Quỷ Linh Môn bọn họ cũng đã tung ra hơn một trăm cái lệnh bài cho các tông phái nhỏ và các vị tán tu.

            Bây giờ sắp tới lúc nhập cốc nên ở Xương Châu trở nên náo nhiệt hơn. Còn ở vùng phụ cận của Vạn Lĩnh Sơn Mạch lại có nhiều tu sĩ từ nước khác tới.
        """.trimIndent()
        rebuildWordsAndRender(0, scrollToWord = false)
    }

    private fun rebuildWordsAndRender(startIndex: Int, scrollToWord: Boolean) {
        wordRanges.clear()
        val regex = Regex("\\S+")
        regex.findAll(fullText).forEach { match ->
            wordRanges.add(match.range)
        }
        currentWordIndex = startIndex.coerceIn(0, (wordRanges.size - 1).coerceAtLeast(0))
        binding.tvTitle.text = currentTitle
        renderHighlight(scrollToWord = scrollToWord)
        updateStatusText("Đã dừng")
    }

    private fun renderHighlight(scrollToWord: Boolean) {
        val spannable = SpannableString(fullText)
        if (wordRanges.isNotEmpty() && currentWordIndex in wordRanges.indices) {
            val range = wordRanges[currentWordIndex]
            spannable.setSpan(
                BackgroundColorSpan(Color.parseColor("#F5D37E")),
                range.first,
                range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            spannable.setSpan(
                ForegroundColorSpan(Color.parseColor("#0E0F12")),
                range.first,
                range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        binding.tvReader.text = spannable

        if (scrollToWord && wordRanges.isNotEmpty() && currentWordIndex in wordRanges.indices) {
            val layout = binding.tvReader.layout ?: return
            val line = layout.getLineForOffset(wordRanges[currentWordIndex].first)
            val targetY = (layout.getLineTop(line) - binding.scrollReader.height / 3).coerceAtLeast(0)
            binding.scrollReader.smoothScrollTo(0, targetY)
        }
    }

    private fun startPlayback() {
        if (!ttsReady || wordRanges.isEmpty()) {
            Toast.makeText(this, "TTS đang khởi tạo hoặc chưa có nội dung", Toast.LENGTH_SHORT).show()
            return
        }
        isPlaying = true
        binding.btnPlayPause.text = "❚❚"
        setWakeLock(true)
        speakFrom(currentWordIndex)
    }

    private fun speakFrom(wordIndex: Int) {
        val engine = tts
        if (!ttsReady || engine == null) return
        val startOffset = wordRanges.getOrNull(wordIndex)?.first ?: 0
        if (startOffset >= fullText.length) {
            stopPlayback(resetToStart = true)
            return
        }
        val rawChunk = fullText.substring(startOffset).take(1200)
        val cutPos = rawChunk.lastIndexOfAny(charArrayOf('\n', '.', '!', '?'))
        val chunk = if (cutPos > 200) rawChunk.substring(0, cutPos + 1) else rawChunk
        if (chunk.isBlank()) {
            stopPlayback(resetToStart = true)
            return
        }
        engine.setSpeechRate(speechRate)
        val utteranceId = "utt_$wordIndex"
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        updateStatusText("Đang đọc")
        val res = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (res == TextToSpeech.ERROR) {
            stopPlayback(resetToStart = false)
            binding.tvStatus.text = "TTS từ chối phát (ERROR) — kiểm tra giọng hệ thống"
        }
    }

    private fun stopPlayback(resetToStart: Boolean) {
        isPlaying = false
        tts?.stop()
        binding.btnPlayPause.text = "▶"
        setWakeLock(false)
        if (resetToStart) {
            currentWordIndex = 0
            renderHighlight(scrollToWord = true)
        }
        updateStatusText("Đã dừng")
        saveHistoryEntry()
    }

    private fun updateStatusText(prefix: String) {
        val total = wordRanges.size.coerceAtLeast(1)
        val current = (currentWordIndex + 1).coerceAtMost(total)
        binding.tvStatus.text = "$prefix tại từ $current / $total"
    }

    private fun setWakeLock(enable: Boolean) {
        keepScreenOn = enable
        if (enable) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        updateWakeLockUi()
    }

    private fun updateWakeLockUi() {
        binding.tvWakeLock.text = if (keepScreenOn) "Wake Lock: Đang giữ" else "Wake Lock: Đã nhả"
    }

    private fun showSettingsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val voiceLabels = availableVoices.map { v ->
            val offline = if (v.isNetworkConnectionRequired) "Online" else "Offline"
            "${v.locale.toLanguageTag()} • ${v.name.takeLast(12)} ($offline)"
        }
        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                voiceLabels.ifEmpty { listOf("Giọng mặc định hệ thống") }
            )
            val idx = availableVoices.indexOfFirst { it.name == selectedVoiceName }
            if (idx >= 0) setSelection(idx)
        }

        val rateLabel = TextView(this).apply {
            text = "Tốc độ đọc: ${String.format(Locale.US, "%.1fx", speechRate)}"
            setPadding(0, 24, 0, 8)
        }
        val seekRate = SeekBar(this).apply {
            max = 12
            progress = ((speechRate - 0.6f) * 10).toInt().coerceIn(0, 12)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val r = 0.6f + p * 0.1f
                    rateLabel.text = "Tốc độ đọc: ${String.format(Locale.US, "%.1fx", r)}"
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }

        val wakeSwitch = Switch(this).apply {
            text = "Giữ màn hình sáng khi đọc"
            isChecked = keepScreenOn
            setPadding(0, 24, 0, 0)
        }

        container.addView(TextView(this).apply { text = "Giọng đọc (ưu tiên offline)" })
        container.addView(spinner)
        container.addView(rateLabel)
        container.addView(seekRate)
        container.addView(wakeSwitch)

        AlertDialog.Builder(this)
            .setTitle("Cài đặt đọc")
            .setView(container)
            .setPositiveButton("Áp dụng") { _, _ ->
                if (availableVoices.isNotEmpty() && spinner.selectedItemPosition in availableVoices.indices) {
                    val chosen = availableVoices[spinner.selectedItemPosition]
                    val applied = runCatching {
                        tts?.voice = chosen
                        true
                    }.getOrDefault(false)
                    if (applied) {
                        selectedVoiceName = chosen.name
                    } else {
                        selectedVoiceName = null
                        Toast.makeText(this, "Không áp dụng được giọng này, dùng mặc định", Toast.LENGTH_SHORT).show()
                    }
                }
                speechRate = 0.6f + seekRate.progress * 0.1f
                tts?.setSpeechRate(speechRate)
                setWakeLock(wakeSwitch.isChecked)
                savePrefsAndHistory()
                if (isPlaying) speakFrom(currentWordIndex)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun showHistoryDialog() {
        if (history.isEmpty()) {
            Toast.makeText(this, "Chưa có lịch sử đọc", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = history.mapIndexed { i, item ->
            "${i + 1}. ${item.title} (từ ${item.wordIndex + 1})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Lịch sử gần đây (tối đa 20)")
            .setItems(labels) { _, which ->
                val item = history[which]
                stopPlayback(resetToStart = false)
                currentTitle = item.title
                fullText = item.text
                rebuildWordsAndRender(item.wordIndex, scrollToWord = true)
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun saveHistoryEntry() {
        if (fullText.isBlank()) return
        history.removeAll { it.title == currentTitle }
        history.add(
            0,
            HistoryItem(
                title = currentTitle,
                text = fullText.take(250_000),
                wordIndex = currentWordIndex,
                timestamp = System.currentTimeMillis()
            )
        )
        while (history.size > 20) history.removeAt(history.lastIndex)
        updateHistoryBadge()
        savePrefsAndHistory()
    }

    private fun updateHistoryBadge() {
        binding.tvHistoryBadge.text = history.size.toString()
    }

    private fun savePrefsAndHistory() {
        val prefs = getSharedPreferences("doctotruyen_prefs", Context.MODE_PRIVATE)
        val arr = JSONArray()
        history.forEach { h ->
            arr.put(
                JSONObject()
                    .put("title", h.title)
                    .put("text", h.text)
                    .put("wordIndex", h.wordIndex)
                    .put("timestamp", h.timestamp)
            )
        }
        prefs.edit()
            .putFloat("rate", speechRate)
            .putString("voice", selectedVoiceName)
            .putBoolean("wake", keepScreenOn)
            .putString("history", arr.toString())
            .apply()
    }

    private fun loadPrefsAndHistory() {
        val prefs = getSharedPreferences("doctotruyen_prefs", Context.MODE_PRIVATE)
        speechRate = prefs.getFloat("rate", 1.0f)
        selectedVoiceName = prefs.getString("voice", null)
        keepScreenOn = prefs.getBoolean("wake", false)

        history.clear()
        val raw = prefs.getString("history", null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                history.add(
                    HistoryItem(
                        title = obj.optString("title", "Tài liệu"),
                        text = obj.optString("text", ""),
                        wordIndex = obj.optInt("wordIndex", 0),
                        timestamp = obj.optLong("timestamp", 0L)
                    )
                )
            }
        }
        history.firstOrNull()?.let {
            currentTitle = it.title
            fullText = it.text
            currentWordIndex = it.wordIndex
        }
    }

    override fun onDestroy() {
        stopPlayback(resetToStart = false)
        tts?.shutdown()
        super.onDestroy()
    }
}
