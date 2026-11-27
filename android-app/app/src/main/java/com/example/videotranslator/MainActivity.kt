package com.example.videotranslator

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.Button
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.arthenica.ffmpegkit.FFmpegKit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

data class Segment(val start: Double, val end: Double, val text: String)

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var shareButton: Button
    private lateinit var langSpinner: Spinner
    private var inputFile: File? = null
    private var outputUri: Uri? = null

    private val langs = listOf("en-US", "ar-SA", "fr-FR", "es-ES", "de-DE")
    private val chunkSeconds = 8.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        progress = findViewById(R.id.progress)
        shareButton = findViewById(R.id.shareButton)
        langSpinner = findViewById(R.id.langSpinner)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), 100
            )
        }

        findViewById<Button>(R.id.pickButton).setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "video/*" }
            startActivityForResult(intent, 42)
        }

        findViewById<Button>(R.id.runButton).setOnClickListener {
            val input = inputFile
            if (input == null) {
                toast("اختر فيديو أولاً")
                return@setOnClickListener
            }
            shareButton.isEnabled = false
            lifecycleScope.launch {
                try {
                    val result = withContext(Dispatchers.IO) { process(input) }
                    outputUri = result
                    status("تم!\n${result}")
                    shareButton.isEnabled = true
                    toast("اكتمل المونتاج")
                } catch (e: Exception) {
                    status("خطأ: ${e.message}")
                    toast("فشل: ${e.message}")
                }
            }
        }

        shareButton.setOnClickListener {
            outputUri?.let { uri ->
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "video/mp4")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            }
        }

        copyFont()
    }

    private fun copyFont() {
        val dir = File(cacheDir, "fonts")
        dir.mkdirs()
        assets.open("NotoNaskhArabic.ttf").use { input ->
            File(dir, "NotoNaskhArabic.ttf").outputStream().use { output ->
                input.copyTo(output)
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            val name = "input_${System.currentTimeMillis()}.mp4"
            val dest = File(cacheDir, name)
            contentResolver.openInputStream(uri)?.use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            inputFile = dest
            status("تم اختيار الفيديو: ${dest.length() / 1024} KB")
        }
    }

    private fun status(msg: String) {
        runOnUiThread { statusText.text = msg }
    }

    private fun setProgress(value: Int) {
        runOnUiThread { progress.progress = value }
    }

    private fun toast(msg: String) {
        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    // ------------------------------------------------------------------ //
    private suspend fun process(input: File): Uri {
        val work = File(cacheDir, "job_${System.currentTimeMillis()}").apply { mkdirs() }
        val audio = File(work, "audio.wav")
        val srt = File(work, "subs.srt")
        val output = File(work, "out.mp4")

        status("1/4 استخراج الصوت...")
        runFfmpeg("-y -i ${q(input.path)} -vn -ac 1 -ar 16000 -c:a pcm_s16le ${q(audio.path)}")
        setProgress(15)
        if (!audio.exists() || audio.length() < 1000) {
            throw Exception("لا يوجد صوت في الفيديو")
        }

        val totalSec = (audio.length() - 44) / 32000.0
        val chunks = mutableListOf<Pair<Double, File>>()
        var t = 0.0
        var i = 0
        while (t < totalSec) {
            val dur = Math.min(chunkSeconds, totalSec - t)
            val chunk = File(work, "chunk_${i}.wav")
            runFfmpeg("-y -ss ${String.format(Locale.US, "%.3f", t)} -t ${String.format(Locale.US, "%.3f", dur)} -i ${q(audio.path)} -c:a copy ${q(chunk.path)}")
            chunks += Pair(t, chunk)
            t += dur
            i++
        }
        status("2/4 التعرف على الكلام (${chunks.size} مقاطع) — سيُشغّل الصوت بصوت عالٍ")
        val sourceLang = langs[langSpinner.selectedItemPosition]
        val segments = mutableListOf<Segment>()
        for ((idx, pair) in chunks.withIndex()) {
            setProgress(15 + (idx * 55) / maxOf(1, chunks.size))
            val text = transcribe(pair.second, sourceLang)
            if (text.isNotBlank()) {
                segments += splitIntoSegments(text, pair.first, Math.min(chunkSeconds, totalSec - pair.first))
            }
        }
        if (segments.isEmpty()) throw Exception("لم يتم التعرف على كلام؛ جرّب بيئة هادئة أو سماعة")

        status("3/4 الترجمة إلى العربية...")
        setProgress(75)
        val translated = segments.map { seg ->
            val outText = if (isArabic(seg.text)) seg.text else translate(seg.text, sourceLang, "ar")
            Segment(seg.start, seg.end, outText)
        }

        writeSrt(translated, srt)
        status("4/4 حرق الترجمة داخل الصورة...")
        setProgress(88)
        val fontDir = File(cacheDir, "fonts").path.replace("\\", "\\\\").replace(":", "\\:")
        val srtPath = srt.path.replace("\\", "\\\\").replace(":", "\\:")
        val style = "FontName=Noto Naskh Arabic,FontSize=34," +
                "PrimaryColour=&H00FFFFFF,OutlineColour=&H00000000," +
                "BorderStyle=1,Outline=1,Shadow=0,Alignment=2,MarginV=28"
        val vf = "subtitles=filename=$srtPath:fontsdir=$fontDir:force_style='$style'"
        runFfmpeg("-y -i ${q(input.path)} -vf $vf -c:v libx264 -preset veryfast -crf 20 " +
                "-pix_fmt yuv420p -c:a copy -movflags +faststart ${q(output.path)}")

        setProgress(100)
        return saveToDownloads(output)
    }

    private fun runFfmpeg(command: String) {
        val session = FFmpegKit.execute(command)
        val code = session.returnCode
        if (code == null || !code.isSuccess) {
            throw Exception("FFmpeg فشل: ${session.allLogsAsString.takeLast(500)}")
        }
    }

    private fun q(path: String) = "'" + path.replace("'", "'\\''") + "'"

    private fun writeSrt(segments: List<Segment>, file: File) {
        val sb = StringBuilder()
        segments.forEachIndexed { idx, s ->
            sb.append(idx + 1).append('\n')
            sb.append(fmt(s.start)).append(" --> ").append(fmt(s.end)).append('\n')
            sb.append(s.text.replace("\n", " ")).append("\n\n")
        }
        file.writeText(sb.toString(), Charsets.UTF_8)
    }

    private fun fmt(sec: Double): String {
        val ms = (sec * 1000).toLong().coerceAtLeast(0)
        val h = ms / 3_600_000
        val m = (ms % 3_600_000) / 60_000
        val s = (ms % 60_000) / 1000
        val milli = ms % 1000
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, milli)
    }

    private fun isArabic(text: String): Boolean {
        val arabic = Regex("[\\u0600-\\u06FF]").findAll(text).count()
        return arabic.toDouble() / maxOf(1, text.length) > 0.2
    }

    private fun splitIntoSegments(text: String, start: Double, duration: Double): List<Segment> {
        val sentences = text.split(Regex("(?<=[.!?؟])\\s+")).filter { it.isNotBlank() }
        val weights = sentences.map { it.split(Regex("\\s+")).size.coerceAtLeast(1) }
        val total = weights.sum().toDouble()
        var cursor = start
        return sentences.mapIndexed { idx, sentence ->
            val len = duration * weights[idx] / total
            val seg = Segment(cursor, cursor + len, sentence.trim())
            cursor += len
            seg
        }
    }

    private fun translate(text: String, from: String, to: String): String {
        val langPair = "${from.split("-")[0]}|$to"
        val url = "https://api.mymemory.translated.net/get?q=" +
                URLEncoder.encode(text, "UTF-8") + "&langpair=" +
                URLEncoder.encode(langPair, "UTF-8")
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        val response = conn.inputStream.bufferedReader().use { it.readText() }
        val json = JSONObject(response)
        val data = json.getJSONObject("responseData")
        val translated = data.optString("translatedText", "")
        if (translated.isBlank()) throw Exception("فشلت الترجمة: ${data.optString("responseDetails")}")
        return translated
    }

    // SpeechRecognizer يعمل من الميكروفون، لذا نشغّل مقطع الصوت عبر السماعة
    // أثناء الاستماع، ثم نوزّع النص على زمن المقطع.
    private suspend fun transcribe(chunk: File, language: String): String =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this@MainActivity)
            val player = MediaPlayer()
            var finished = false
            val handler = Handler(Looper.getMainLooper())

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
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onResults(results: android.os.Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    done(list?.firstOrNull() ?: "")
                }
                override fun onError(error: Int) = done("")
                override fun onEndOfSpeech() { handler.postDelayed({ done("") }, 1200) }
                override fun onReadyForSpeech(params: android.os.Bundle?) {
                    try {
                        player.setDataSource(chunk.path)
                        player.setVolume(1f, 1f)
                        player.prepare()
                        player.start()
                        player.setOnCompletionListener { handler.postDelayed({ done("") }, 1000) }
                    } catch (e: Exception) {
                        done("")
                    }
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onPartialResults(partialResults: android.os.Bundle?) {}
                override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
            })

            handler.postDelayed({ done("") }, 20000)
            try {
                recognizer.startListening(intent)
            } catch (e: Exception) {
                done("")
            }
        }

    private fun saveToDownloads(file: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, "subtitled_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw Exception("تعذّر إنشاء ملف في Downloads")
        contentResolver.openOutputStream(uri)?.use { out ->
            FileInputStream(file).use { it.copyTo(out) }
        }
        return uri
    }
}
