package com.example.videotranslator

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.view.View
import android.widget.Button
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class Segment(val start: Double, val end: Double, val text: String)

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var langSpinner: Spinner
    private lateinit var videoView: VideoView
    private lateinit var overlay: SubtitleView
    private var videoUri: Uri? = null
    private var srtUri: Uri? = null
    private var segments: List<Segment> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private val langs = listOf("en-US", "ar-SA", "fr-FR", "es-ES", "de-DE")
    private val chunkSeconds = 8.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        progress = findViewById(R.id.progress)
        langSpinner = findViewById(R.id.langSpinner)
        videoView = findViewById(R.id.videoView)
        overlay = findViewById(R.id.subtitleOverlay)

        val controller = MediaController(this)
        controller.setAnchorView(videoView)
        videoView.setMediaController(controller)
        overlay.typeface = Typeface.createFromAsset(assets, "NotoNaskhArabic.ttf")

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 100)
        }

        findViewById<Button>(R.id.pickButton).setOnClickListener {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).apply { type = "video/*" }, 42)
        }

        findViewById<Button>(R.id.runButton).setOnClickListener {
            val uri = videoUri
            if (uri == null) {
                toast("اختر فيديو أولاً")
                return@setOnClickListener
            }
            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { process(uri) }
                    segments = result.first
                    srtUri = result.second
                    status("تم! ${segments.size} جملة محفوظة في Downloads")
                    findViewById<Button>(R.id.shareButton).isEnabled = true
                    videoView.setVideoURI(uri)
                    videoView.start()
                    startOverlayLoop()
                    toast("اكتمل — الترجمة تظهر داخل الإطار أثناء التشغيل")
                } catch (e: Exception) {
                    status("خطأ: ${e.message}")
                    toast("فشل: ${e.message}")
                }
            }
        }

        findViewById<Button>(R.id.shareButton).setOnClickListener {
            srtUri?.let { uri ->
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/x-subrip")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        }
    }

    private fun startOverlayLoop() {
        handler.removeCallbacksAndMessages(null)
        fun tick() {
            val pos = videoView.currentPosition / 1000.0
            overlay.current = segments.firstOrNull { pos in it.start..it.end }?.text.orEmpty()
            overlay.invalidate()
            if (videoView.isPlaying) handler.postDelayed({ tick() }, 100)
        }
        handler.post { tick() }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK && data?.data != null) {
            videoUri = data.data!!
            status("تم اختيار الفيديو — اضغط ابدأ")
        }
    }

    private fun status(msg: String) = runOnUiThread { statusText.text = msg }
    private fun updateProgress(v: Int) = runOnUiThread { progress.progress = v }
    private fun toast(msg: String) = runOnUiThread {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private suspend fun process(uri: Uri): Pair<List<Segment>, Uri> {
        val retriever = MediaMetadataRetriever()
        retriever.setDataSource(this, uri)
        val totalSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L) / 1000.0
        retriever.release()
        if (totalSec <= 0) throw Exception("تعذّر قراءة مدة الفيديو")

        val language = langs[langSpinner.selectedItemPosition]
        val found = mutableListOf<Segment>()
        var t = 0.0
        var idx = 0
        while (t < totalSec) {
            val dur = Math.min(chunkSeconds, totalSec - t)
            updateProgress(10 + ((t / totalSec) * 70).toInt())
            val text = transcribe(uri, language, (t * 1000).toInt(), (dur * 1000).toInt())
            if (text.isNotBlank()) {
                found += splitIntoSegments(text, t, dur)
            }
            t += dur
            idx++
        }
        if (found.isEmpty()) throw Exception("لم يتم التعرف على كلام؛ استخدم بيئة هادئة أو سماعة")

        status("جارٍ الترجمة إلى العربية...")
        updateProgress(85)
        val translated = found.map { seg ->
            if (isArabic(seg.text)) seg else seg.copy(
                text = translate(seg.text, language.split("-")[0], "ar")
            )
        }
        val srt = writeSrt(translated)
        updateProgress(100)
        return Pair(translated, srt)
    }

    private fun splitIntoSegments(text: String, start: Double, duration: Double): List<Segment> {
        val sentences = text.split(Regex("(?<=[.!?؟])\\s+")).filter { it.isNotBlank() }
        val weights = sentences.map { it.split(Regex("\\s+")).size.coerceAtLeast(1) }
        val total = weights.sum().toDouble()
        var cursor = start
        return sentences.mapIndexed { i, s ->
            val len = duration * weights[i] / total
            val seg = Segment(cursor, cursor + len, s.trim())
            cursor += len
            seg
        }
    }

    private fun isArabic(text: String): Boolean {
        val arabic = Regex("[\\u0600-\\u06FF]").findAll(text).count()
        return arabic.toDouble() / maxOf(1, text.length) > 0.2
    }

    private fun translate(text: String, from: String, to: String): String {
        val pair = URLEncoder.encode("$from|$to", "UTF-8")
        val url = "https://api.mymemory.translated.net/get?q=" +
                URLEncoder.encode(text, "UTF-8") + "&langpair=$pair"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        val data = json.getJSONObject("responseData")
        val out = data.optString("translatedText", "")
        if (out.isBlank()) throw Exception("فشل الترجمة")
        return out
    }

    private fun writeSrt(segments: List<Segment>): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "subtitles_${System.currentTimeMillis()}.srt")
            put(MediaStore.Downloads.MIME_TYPE, "application/x-subrip")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw Exception("تعذّر إنشاء ملف SRT")
        fun fmt(sec: Double): String {
            val ms = (sec * 1000).toLong().coerceAtLeast(0)
            return String.format(
                Locale.US, "%02d:%02d:%02d,%03d",
                ms / 3_600_000, (ms % 3_600_000) / 60_000, (ms % 60_000) / 1000, ms % 1000
            )
        }
        contentResolver.openOutputStream(uri)?.use { out ->
            OutputStreamWriter(out, Charsets.UTF_8).use { w ->
                segments.forEachIndexed { i, s ->
                    w.write("${i + 1}\n${fmt(s.start)} --> ${fmt(s.end)}\n${s.text}\n\n")
                }
            }
        }
        return uri
    }

    private suspend fun transcribe(
        uri: Uri, language: String, startMs: Int, durationMs: Int
    ): String = suspendCancellableCoroutine { cont ->
        val recognizer = SpeechRecognizer.createSpeechRecognizer(this@MainActivity)
        val player = MediaPlayer()
        var finished = false
        val h = Handler(Looper.getMainLooper())

        fun done(value: String) {
            if (finished) return
            finished = true
            try { player.stop() } catch (_: Exception) {}
            try { player.release() } catch (_: Exception) {}
            try { recognizer.stopListening() } catch (_: Exception) {}
            try { recognizer.destroy() } catch (_: Exception) {}
            cont.resume(value) {}
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onResults(results: Bundle?) {
                done(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")
            }
            override fun onError(error: Int) = done("")
            override fun onEndOfSpeech() { h.postDelayed({ done("") }, 1000) }
            override fun onReadyForSpeech(params: Bundle?) {
                try {
                    player.setDataSource(this@MainActivity, uri)
                    player.setVolume(1f, 1f)
                    player.seekTo(startMs)
                    player.prepare()
                    player.start()
                    h.postDelayed({ done("") }, durationMs.toLong() + 1500)
                } catch (e: Exception) { done("") }
            }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onPartialResults(partial: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        h.postDelayed({ done("") }, durationMs.toLong() + 6000)
        try { recognizer.startListening(intent) } catch (e: Exception) { done("") }
    }

    // رسم الترجمة داخل الصورة (أسفل الوسط) بخط عربي ومن اليمين لليسار
    class SubtitleView(context: android.content.Context) : View(context) {
        var typeface: Typeface? = null
        var current: String = ""
        private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 26f * context.resources.displayMetrics.density
            color = Color.WHITE
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (current.isBlank()) return
            paint.typeface = typeface
            val width = (this.width - 48).coerceAtLeast(100)
            val layout = StaticLayout.Builder.obtain(current, 0, current.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setLineSpacing(2f, 1f)
                .build()
            val x = (this.width - layout.width) / 2f
            val y = this.height - layout.height - 24f * context.resources.displayMetrics.density
            // حد أسود رفيع ثم نص أبيض
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = Color.BLACK
            canvas.save()
            canvas.translate(x, y)
            layout.draw(canvas)
            canvas.restore()
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.save()
            canvas.translate(x, y)
            layout.draw(canvas)
            canvas.restore()
        }
    }
}
