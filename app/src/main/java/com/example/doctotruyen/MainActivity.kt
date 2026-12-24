package com.example.doctotruyen

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.example.doctotruyen.databinding.ActivityMainBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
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

    private var currentChunkStartOffset = 0
    private var currentChunkEndWordIndex = 0

    private var speechRate = 1.05f
    private var pitch = 1.0f
    private var fontSizeSp = 21f
    private var preferOffline = true
    private var keepScreenOn = false
    private var autoScroll = true
    private var selectedPresetId = R.id.chipDefault
    private var selectedVoiceName: String? = null

    private val allVoices = mutableListOf<android.speech.tts.Voice>()
    private val displayedVoices = mutableListOf<android.speech.tts.Voice>()
    private val history = mutableListOf<HistoryItem>()

    private var audioFocusRequest: AudioFocusRequest? = null
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }

    private val pickDocLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) loadFromUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        loadPrefsAndHistory()
        binding.tvReader.textSize = fontSizeSp

        tts = TextToSpeech(this, this)
        bindEvents()

        if (fullText.isBlank()) loadSampleStory()
        else rebuildWordsAndRender(currentWordIndex, scrollToWord = false)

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
        val avail = engine?.isLanguageAvailable(viLocale) ?: TextToSpeech.LANG_MISSING_DATA
        engine?.language = if (avail >= TextToSpeech.LANG_AVAILABLE) viLocale else Locale.getDefault()

        refreshVoicesList()
        applyVoiceSelection(selectedVoiceName)
        engine?.setSpeechRate(speechRate)
        engine?.setPitch(pitch)

        engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onRangeStart(utteranceId: String?, start: Int, end: Int, frame: Int) {
                if (utteranceId == "test_voice") return
                runOnUiThread {
                    if (!isPlaying) return@runOnUiThread
                    val absStart = (currentChunkStartOffset + start).coerceIn(0, fullText.lastIndex.coerceAtLeast(0))
                    val idx = findWordIndexByOffset(absStart)
                    if (idx != currentWordIndex) {
                        currentWordIndex = idx
                        renderHighlight(scrollToWord = autoScroll)
                        updateStatusText("Đang đọc")
                    }
                }
            }

            override fun onDone(utteranceId: String?) {
                if (utteranceId == "test_voice") return
                runOnUiThread {
                    if (!isPlaying) return@runOnUiThread
                    val nextIdx = (currentChunkEndWordIndex + 1).coerceAtLeast(currentWordIndex + 1)
                    if (nextIdx < wordRanges.size) {
                        currentWordIndex = nextIdx
                        speakFrom(currentWordIndex)
                    } else {
                        stopPlayback(resetToStart = true)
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
                    binding.tvStatus.text = "Lỗi TTS (mã $errorCode) — đổi giọng hoặc kiểm tra dữ liệu VI"
                }
            }
        })
    }

    private fun refreshVoicesList() {
        val engine = tts ?: return
        allVoices.clear()
        engine.voices?.let { voices ->
            val sorted = voices.sortedWith(
                compareBy<android.speech.tts.Voice> { if (it.locale.language == "vi") 0 else 1 }
                    .thenBy { if (it.features.contains("notInstalled")) 1 else 0 }
                    .thenBy { if (it.isNetworkConnectionRequired) 1 else 0 }
                    .thenBy { it.name }
            )
            allVoices.addAll(sorted)
        }
        rebuildDisplayedVoices()
    }

    private fun rebuildDisplayedVoices() {
        displayedVoices.clear()
        val filtered = if (preferOffline) {
            allVoices.filter { !it.isNetworkConnectionRequired }
        } else {
            allVoices
        }
        displayedVoices.addAll(filtered.ifEmpty { allVoices })
    }

    private fun applyVoiceSelection(voiceName: String?) {
        val engine = tts ?: return
        if (voiceName.isNullOrBlank()) {
            engine.language = Locale("vi", "VN")
            return
        }
        val target = allVoices.firstOrNull { it.name == voiceName } ?: return
        val ok = runCatching {
            engine.voice = target
            true
        }.getOrDefault(false)
        if (!ok) {
            selectedVoiceName = null
            engine.language = Locale("vi", "VN")
        }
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

        binding.btnHistory.setOnClickListener { showHistoryDialog() }

        binding.btnPlayPause.setOnClickListener {
            if (isPlaying) stopPlayback(resetToStart = false) else startPlayback()
        }

        binding.btnStop.setOnClickListener { stopPlayback(resetToStart = true) }

        binding.btnPrev.setOnClickListener {
            if (wordRanges.isEmpty()) return@setOnClickListener
            val wasPlaying = isPlaying
            stopPlayback(resetToStart = false)
            currentWordIndex = (currentWordIndex - 15).coerceAtLeast(0)
            renderHighlight(scrollToWord = autoScroll)
            updateStatusText("Đã dừng")
            if (wasPlaying) startPlayback()
        }

        binding.btnNext.setOnClickListener {
            if (wordRanges.isEmpty()) return@setOnClickListener
            val wasPlaying = isPlaying
            stopPlayback(resetToStart = false)
            currentWordIndex = (currentWordIndex + 15).coerceAtMost(wordRanges.lastIndex)
            renderHighlight(scrollToWord = autoScroll)
            updateStatusText("Đã dừng")
            if (wasPlaying) startPlayback()
        }

        binding.btnSettings.setOnClickListener { showSettingsBottomSheet() }
    }

    private fun showSettingsBottomSheet() {
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.dialog_reader_settings, null)
        sheet.setContentView(view)

        val btnClose = view.findViewById<MaterialButton>(R.id.btnCloseSettings)
        val chipGroup = view.findViewById<ChipGroup>(R.id.chipGroupPreset)
        val spVoices = view.findViewById<Spinner>(R.id.spVoices)
        val tvRateValue = view.findViewById<TextView>(R.id.tvRateValue)
        val seekRate = view.findViewById<SeekBar>(R.id.seekRate)
        val tvFontSizeValue = view.findViewById<TextView>(R.id.tvFontSizeValue)
        val seekFontSize = view.findViewById<SeekBar>(R.id.seekFontSize)
        val cbPreferOffline = view.findViewById<CheckBox>(R.id.cbPreferOffline)
        val cbKeepScreenOn = view.findViewById<CheckBox>(R.id.cbKeepScreenOn)
        val cbAutoScroll = view.findViewById<CheckBox>(R.id.cbAutoScroll)
        val btnTestVoice = view.findViewById<MaterialButton>(R.id.btnTestVoice)

        btnClose.setOnClickListener { sheet.dismiss() }

        fun syncRateUi() {
            tvRateValue.text = String.format(Locale.US, "%.2fx", speechRate)
            seekRate.progress = ((speechRate - 0.6f) / 0.1f).toInt().coerceIn(0, 14)
        }

        fun bindVoicesAdapter() {
            rebuildDisplayedVoices()
            val labels = mutableListOf("Mặc định hệ thống (Tiếng Việt)")
            labels.addAll(
                displayedVoices.map { v ->
                    val mode = if (v.isNetworkConnectionRequired) "Online" else "Offline"
                    "${v.locale.toLanguageTag()} • ${v.name.takeLast(14)} ($mode)"
                }
            )
            spVoices.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
            val idx = displayedVoices.indexOfFirst { it.name == selectedVoiceName }
            spVoices.setSelection(if (idx >= 0) idx + 1 else 0)
        }

        chipGroup.check(selectedPresetId)
        bindVoicesAdapter()
        syncRateUi()

        seekFontSize.progress = (fontSizeSp - 16f).toInt().coerceIn(0, 14)
        tvFontSizeValue.text = "${fontSizeSp.toInt()}sp"

        cbPreferOffline.isChecked = preferOffline
        cbKeepScreenOn.isChecked = keepScreenOn
        cbAutoScroll.isChecked = autoScroll

        chipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            val id = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            selectedPresetId = id
            when (id) {
                R.id.chipDefault -> { speechRate = 1.05f; pitch = 1.0f }
                R.id.chipSoftFemale -> { speechRate = 0.95f; pitch = 1.15f }
                R.id.chipWarmFemale -> { speechRate = 0.92f; pitch = 0.92f }
                R.id.chipMaleStory -> { speechRate = 1.0f; pitch = 0.80f }
                R.id.chipFastRead -> { speechRate = 1.45f; pitch = 1.0f }
            }
            syncRateUi()
            tts?.setSpeechRate(speechRate)
            tts?.setPitch(pitch)
            savePrefsAndHistory()
        }

        spVoices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p0: AdapterView<*>?, p1: View?, pos: Int, id: Long) {
                if (pos == 0) {
                    selectedVoiceName = null
                    tts?.language = Locale("vi", "VN")
                    savePrefsAndHistory()
                    return
                }
                val chosen = displayedVoices.getOrNull(pos - 1) ?: return
                selectedVoiceName = chosen.name
                applyVoiceSelection(chosen.name)
                savePrefsAndHistory()
            }
            override fun onNothingSelected(p0: AdapterView<*>?) {}
        }

        seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                speechRate = 0.6f + progress * 0.1f
                tvRateValue.text = String.format(Locale.US, "%.2fx", speechRate)
                if (fromUser) {
                    tts?.setSpeechRate(speechRate)
                    savePrefsAndHistory()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        seekFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                fontSizeSp = 16f + progress
                tvFontSizeValue.text = "${fontSizeSp.toInt()}sp"
                binding.tvReader.textSize = fontSizeSp
                if (fromUser) savePrefsAndHistory()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        cbPreferOffline.setOnCheckedChangeListener { _, checked ->
            preferOffline = checked
            bindVoicesAdapter()
            savePrefsAndHistory()
        }

        cbKeepScreenOn.setOnCheckedChangeListener { _, checked ->
            setWakeLock(checked)
            savePrefsAndHistory()
        }

        cbAutoScroll.setOnCheckedChangeListener { _, checked ->
            autoScroll = checked
            savePrefsAndHistory()
        }

        btnTestVoice.setOnClickListener {
            val engine = tts
            if (!ttsReady || engine == null) {
                Toast.makeText(this, "TTS chưa sẵn sàng", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            engine.setSpeechRate(speechRate)
            engine.setPitch(pitch)
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, "test_voice")
            }
            val res = engine.speak(
                "Nghe thử giọng đọc tiếng Việt cho ứng dụng Đọc To.",
                TextToSpeech.QUEUE_FLUSH,
                params,
                "test_voice"
            )
            if (res == TextToSpeech.ERROR) {
                binding.tvStatus.text = "Nghe thử thất bại — kiểm tra gói tiếng Việt TTS"
            }
        }

        sheet.show()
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
            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    }

    private fun loadSampleStory() {
        currentTitle = "Truyện mẫu — Đọc To"
        fullText = """
            Cuối cùng bọn họ cũng nguyện ý đề ra một phương pháp là đồng ý cung cấp một số lệnh bài cho các tông phái. Chỉ cần có lệnh bài này thì khi đến các khe hở không gian ở Trụy Ma cốc sẽ được đi vào.

            Đương nhiên việc làm này sẽ làm cho các vị tán tu bất mãn. Vì vậy Quỷ Linh Môn bọn họ cũng đã tung ra hơn một trăm cái lệnh bài cho các tông phái nhỏ và các vị tán tu.
        """.trimIndent()
        rebuildWordsAndRender(0, scrollToWord = false)
    }

    private fun rebuildWordsAndRender(startIndex: Int, scrollToWord: Boolean) {
        wordRanges.clear()
        Regex("\\S+").findAll(fullText).forEach { wordRanges.add(it.range) }
        currentWordIndex = startIndex.coerceIn(0, (wordRanges.size - 1).coerceAtLeast(0))
        binding.tvTitle.text = currentTitle
        renderHighlight(scrollToWord = scrollToWord)
        updateStatusText("Đã dừng")
    }

    private fun findWordIndexByOffset(absOffset: Int): Int {
        var lo = 0
        var hi = wordRanges.lastIndex
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val r = wordRanges[mid]
            when {
                absOffset < r.first -> hi = mid - 1
                absOffset > r.last -> lo = mid + 1
                else -> return mid
            }
            if (r.first <= absOffset) best = mid
        }
        return best.coerceAtLeast(0)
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

    private fun requestAudioFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { focusChange ->
                    if (focusChange == AudioManager.AUDIOFOCUS_LOSS) {
                        runOnUiThread { stopPlayback(resetToStart = false) }
                    }
                }
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun releaseAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            audioFocusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
    }

    private fun startPlayback() {
        if (!ttsReady || wordRanges.isEmpty()) {
            Toast.makeText(this, "TTS đang khởi tạo hoặc chưa có nội dung", Toast.LENGTH_SHORT).show()
            return
        }
        requestAudioFocus()
        isPlaying = true
        binding.btnPlayPause.text = "❚❚"
        setWakeLock(true)
        speakFrom(currentWordIndex)
    }

    private fun speakFrom(wordIndex: Int) {
        val engine = tts
        if (!ttsReady || engine == null) return
        val safeIdx = wordIndex.coerceIn(0, wordRanges.lastIndex)
        val startOffset = wordRanges[safeIdx].first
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

        currentChunkStartOffset = startOffset
        val chunkEndAbs = (startOffset + chunk.length - 1).coerceAtLeast(startOffset)
        currentChunkEndWordIndex = findWordIndexByOffset(chunkEndAbs).coerceAtLeast(safeIdx)
        currentWordIndex = safeIdx

        engine.setSpeechRate(speechRate)
        engine.setPitch(pitch)
        val utteranceId = "utt_$safeIdx"
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        renderHighlight(scrollToWord = autoScroll)
        updateStatusText("Đang đọc")
        val res = engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        if (res == TextToSpeech.ERROR) {
            stopPlayback(resetToStart = false)
            binding.tvStatus.text = "TTS từ chối phát (ERROR) — thử Nghe thử giọng"
        }
    }

    private fun stopPlayback(resetToStart: Boolean) {
        isPlaying = false
        tts?.stop()
        releaseAudioFocus()
        binding.btnPlayPause.text = "▶"
        setWakeLock(false)
        if (resetToStart) {
            currentWordIndex = 0
            renderHighlight(scrollToWord = autoScroll)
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
        if (enable) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateWakeLockUi()
    }

    private fun updateWakeLockUi() {
        binding.tvWakeLock.text = if (keepScreenOn) "Wake Lock: Đang giữ" else "Wake Lock: Đã nhả"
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
                rebuildWordsAndRender(item.wordIndex, scrollToWord = autoScroll)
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
            .putFloat("pitch", pitch)
            .putFloat("fontSize", fontSizeSp)
            .putBoolean("preferOffline", preferOffline)
            .putBoolean("wake", keepScreenOn)
            .putBoolean("autoScroll", autoScroll)
            .putInt("presetId", selectedPresetId)
            .putString("voice", selectedVoiceName)
            .putString("history", arr.toString())
            .apply()
    }

    private fun loadPrefsAndHistory() {
        val prefs = getSharedPreferences("doctotruyen_prefs", Context.MODE_PRIVATE)
        speechRate = prefs.getFloat("rate", 1.05f)
        pitch = prefs.getFloat("pitch", 1.0f)
        fontSizeSp = prefs.getFloat("fontSize", 21f)
        preferOffline = prefs.getBoolean("preferOffline", true)
        keepScreenOn = prefs.getBoolean("wake", false)
        autoScroll = prefs.getBoolean("autoScroll", true)
        selectedPresetId = prefs.getInt("presetId", R.id.chipDefault)
        selectedVoiceName = prefs.getString("voice", null)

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
