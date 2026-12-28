package com.ferhat.defter

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import androidx.annotation.RequiresApi
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizer
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Dersi dinleyip Türkçe yazıya çevirir. Önce ML Kit'in cihaz içi tanıması denenir (internetsiz, ücretsiz);
 * cihaz desteklemiyorsa tabletin kendi konuşma tanıması kullanılır. İkisi de oturumu kendiliğinden
 * bitirebildiği için, dinleme durdurulana kadar yeni oturum açılır.
 *
 * Sayfaya giden olaylar: download (yüzde), listen (motor), partial, final, error, end.
 * Bütün işlevler ana iş parçacığından çağrılmalıdır.
 */
class LessonListener(private val activity: Activity, private val sink: Sink) {
    fun interface Sink {
        fun send(kind: String, data: String)
    }

    @Volatile
    var isActive = false
        private set

    private val scope = MainScope()
    private var job: Job? = null
    private var onDevice: SpeechRecognizer? = null
    private var system: android.speech.SpeechRecognizer? = null
    private var pending = ""
    private var lastPartialAt = 0L
    private var failures = 0

    fun start() {
        if (isActive || job?.isActive == true) return
        isActive = true
        pending = ""
        failures = 0
        job = scope.launch {
            val handled = Build.VERSION.SDK_INT >= 31 && listenOnDevice()
            if (isActive && !handled) startSystem()
        }
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        val running = job
        scope.launch {
            // Son cümlenin sonucu gelebilsin diye kısa bir süre beklenir.
            if (system != null) {
                runCatching { system?.stopListening() }
                withTimeoutOrNull(2000) { while (system != null) delay(50) }
            } else if (running?.isActive == true) {
                withTimeoutOrNull(4000) {
                    runCatching { onDevice?.stopRecognition() }
                    running.join()
                }
                running.cancel()
            }
            finish()
        }
    }

    private fun finish() {
        closeSystem()
        flushPending()
        isActive = false
        sink.send("end", "")
    }

    private fun partial(text: String) {
        pending = text
        val now = SystemClock.elapsedRealtime()
        if (now - lastPartialAt < 200) return
        lastPartialAt = now
        sink.send("partial", text)
    }

    private fun final(text: String) {
        pending = ""
        if (text.isNotBlank()) sink.send("final", text.trim())
    }

    /** Oturum kesin sonuç vermeden kapanırsa ekranda görünen söz kaybolmasın. */
    private fun flushPending() = final(pending)

    // ---- ML Kit, cihaz içinde ----

    /** Dinleme kullanıcı tarafından durdurulana kadar sürdüyse true, bu yol çalışmadıysa false. */
    @RequiresApi(31)
    private suspend fun listenOnDevice(): Boolean {
        var client: SpeechRecognizer? = null
        try {
            client = SpeechRecognition.getClient(speechRecognizerOptions {
                locale = Locale.forLanguageTag("tr-TR")
                preferredMode = SpeechRecognizerOptions.Mode.MODE_BASIC
            })
            onDevice = client
            val status = client.checkStatus()
            if (status == FeatureStatus.UNAVAILABLE) return false
            if (status != FeatureStatus.AVAILABLE && !download(client)) return false
            var quickEnds = 0
            while (isActive) {
                val began = SystemClock.elapsedRealtime()
                sink.send("listen", "cihaz")
                val heard = try {
                    session(client)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                flushPending()
                if (heard || SystemClock.elapsedRealtime() - began > 8000) quickEnds = 0
                else if (isActive && ++quickEnds >= 3) return false
                if (isActive) delay(150)
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return false
        } finally {
            onDevice = null
            runCatching { client?.close() }
        }
    }

    private suspend fun session(client: SpeechRecognizer): Boolean {
        var heard = false
        client.startRecognition(speechRecognizerRequest { audioSource = AudioSource.fromMic() })
            .transformWhile {
                emit(it)
                it !is SpeechRecognizerResponse.CompletedResponse && it !is SpeechRecognizerResponse.ErrorResponse
            }
            .collect {
                when (it) {
                    is SpeechRecognizerResponse.PartialTextResponse -> partial(it.text)
                    is SpeechRecognizerResponse.FinalTextResponse -> {
                        heard = true
                        final(it.text)
                    }
                    else -> {}
                }
            }
        return heard
    }

    private suspend fun download(client: SpeechRecognizer): Boolean {
        var total = 0L
        var done = false
        sink.send("download", "0")
        client.download()
            .transformWhile {
                emit(it)
                it !is DownloadStatus.DownloadCompleted && it !is DownloadStatus.DownloadFailed
            }
            .collect {
                when (it) {
                    is DownloadStatus.DownloadStarted -> total = it.bytesToDownload
                    is DownloadStatus.DownloadProgress ->
                        if (total > 0) sink.send("download", (it.totalBytesDownloaded * 100 / total).toString())
                    is DownloadStatus.DownloadCompleted -> done = true
                    else -> {}
                }
            }
        return done
    }

    // ---- Tabletin kendi konuşma tanıması ----

    private fun startSystem() {
        if (!android.speech.SpeechRecognizer.isRecognitionAvailable(activity)) {
            fail("Bu tablette konuşma tanıma bulunamadı. Google uygulamasını kurup ya da güncelleyip yeniden deneyin")
            return
        }
        system = android.speech.SpeechRecognizer.createSpeechRecognizer(activity).also {
            it.setRecognitionListener(systemListener)
        }
        listenSystem()
    }

    private fun listenSystem() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
        if (Build.VERSION.SDK_INT >= 33) {
            // Uzun konuşma tek oturumda, parça parça gelsin.
            i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 60000)
            i.putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS)
            i.putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, RecognizerIntent.FORMATTING_OPTIMIZE_QUALITY)
        }
        try {
            system?.startListening(i)
            sink.send("listen", "sistem")
        } catch (e: Exception) {
            fail("Dinleme başlatılamadı: " + e.message)
        }
    }

    private fun again(wait: Long) {
        flushPending()
        if (!isActive) {
            closeSystem()
            return
        }
        scope.launch {
            delay(wait)
            if (isActive && system != null) listenSystem()
        }
    }

    private fun fail(message: String) {
        sink.send("error", message)
        finish()
    }

    private fun closeSystem() {
        runCatching { system?.destroy() }
        system = null
    }

    private val systemListener = object : RecognitionListener {
        private fun text(b: Bundle?) =
            b?.getStringArrayList(android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

        override fun onPartialResults(b: Bundle?) {
            val t = text(b)
            if (t.isNotBlank()) {
                failures = 0
                partial(t)
            }
        }

        override fun onSegmentResults(b: Bundle) {
            failures = 0
            final(text(b))
        }

        override fun onEndOfSegmentedSession() = again(100)

        override fun onResults(b: Bundle?) {
            failures = 0
            final(text(b))
            again(100)
        }

        override fun onError(code: Int) {
            when (code) {
                android.speech.SpeechRecognizer.ERROR_NO_MATCH,
                android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> again(150)
                android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    fail("Mikrofon izni verilmedi. Tablet ayarlarından Defter için mikrofona izin verin")
                12, 13 -> fail("Tablette Türkçe konuşma paketi yok. Google uygulamasının ses ayarlarından Türkçeyi indirin")
                else ->
                    if (isActive && ++failures >= 6) fail(
                        if (code == android.speech.SpeechRecognizer.ERROR_NETWORK ||
                            code == android.speech.SpeechRecognizer.ERROR_NETWORK_TIMEOUT
                        ) "İnternet bağlantısı kesildi, dinleme durdu"
                        else "Konuşma tanıma durdu (hata $code)"
                    ) else again(400L * maxOf(1, failures))
            }
        }

        override fun onReadyForSpeech(b: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(v: Float) {}
        override fun onBufferReceived(b: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(type: Int, b: Bundle?) {}
    }
}
