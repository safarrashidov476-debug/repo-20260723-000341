package uz.safar.ttsproxy

import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// RHVoice's actual engine package - synthesis is delegated to it after preprocessing.
private const val RHVOICE_PACKAGE = "com.github.olga_yakovleva.rhvoice.android"

class PhoneGroupingTtsService : TextToSpeechService() {

    private lateinit var engine: TextToSpeech
    @Volatile private var engineReady = false
    @Volatile private var stopRequested = false

    override fun onCreate() {
        super.onCreate()
        engine = TextToSpeech(this, { status ->
            engineReady = status == TextToSpeech.SUCCESS
        }, RHVOICE_PACKAGE)
    }

    override fun onDestroy() {
        if (::engine.isInitialized) {
            engine.shutdown()
        }
        super.onDestroy()
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        return TextToSpeech.LANG_AVAILABLE
    }

    override fun onGetLanguage(): Array<String> {
        val locale = Locale.getDefault()
        return arrayOf(locale.isO3Language, locale.isO3Country, "")
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        return TextToSpeech.LANG_AVAILABLE
    }

    override fun onStop() {
        stopRequested = true
        if (::engine.isInitialized) {
            engine.stop()
        }
    }

    private fun groupPhoneNumbers(text: String): String {
        var result = text
        // +998 followed by 9 digits -> +998 XX XXX XX XX
        result = result.replace(Regex("(?<!\\d)\\+998(\\d{2})(\\d{3})(\\d{2})(\\d{2})(?!\\d)"), "+998 $1 $2 $3 $4")
        // bare 9-digit local numbers -> XX XXX XX XX
        result = result.replace(Regex("(?<!\\d)(\\d{2})(\\d{3})(\\d{2})(\\d{2})(?!\\d)"), "$1 $2 $3 $4")
        return result
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        if (!engineReady) {
            // give the underlying RHVoice engine a moment to finish binding
            var waited = 0
            while (!engineReady && waited < 3000) {
                Thread.sleep(100)
                waited += 100
            }
        }
        if (!engineReady) {
            callback.error()
            return
        }

        stopRequested = false
        val fullText = groupPhoneNumbers(request.charSequenceText.toString())
        val chunks = splitIntoChunks(fullText)

        var started = false
        for ((index, chunk) in chunks.withIndex()) {
            if (stopRequested) break

            val outFile = File(cacheDir, "tts_${System.currentTimeMillis()}_$index.wav")
            val latch = CountDownLatch(1)
            val utteranceId = "u${System.currentTimeMillis()}_$index"

            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {}
                override fun onDone(utteranceId: String?) { latch.countDown() }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { latch.countDown() }
                override fun onError(utteranceId: String?, errorCode: Int) { latch.countDown() }
            })

            engine.synthesizeToFile(chunk, Bundle(), outFile, utteranceId)

            var waited = 0L
            val stepMs = 50L
            while (latch.count > 0 && !stopRequested && waited < 15000) {
                latch.await(stepMs, TimeUnit.MILLISECONDS)
                waited += stepMs
            }

            if (stopRequested) {
                outFile.delete()
                break
            }

            if (!outFile.exists() || outFile.length() <= 44) {
                outFile.delete()
                continue
            }

            started = streamWavToCallback(outFile, callback, isFirstChunk = !started)
            outFile.delete()
        }

        callback.done()
    }

    /**
     * Splits text at sentence/clause punctuation so the first chunk can be
     * synthesized and streamed quickly instead of waiting on the whole utterance.
     */
    private fun splitIntoChunks(text: String): List<String> {
        val parts = text.split(Regex("(?<=[.!?;:,])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return if (parts.isEmpty()) listOf(text) else parts
    }

    private fun streamWavToCallback(file: File, callback: SynthesisCallback, isFirstChunk: Boolean): Boolean {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(44)
            raf.readFully(header)

            if (isFirstChunk) {
                val sampleRate = (header[24].toInt() and 0xFF) or
                    ((header[25].toInt() and 0xFF) shl 8) or
                    ((header[26].toInt() and 0xFF) shl 16) or
                    ((header[27].toInt() and 0xFF) shl 24)
                val channels = (header[22].toInt() and 0xFF) or ((header[23].toInt() and 0xFF) shl 8)
                val bitsPerSample = (header[34].toInt() and 0xFF) or ((header[35].toInt() and 0xFF) shl 8)
                val audioFormat = if (bitsPerSample == 16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_8BIT
                callback.start(sampleRate, audioFormat, channels)
            }

            val buffer = ByteArray(callback.maxBufferSize)
            var bytesRead: Int
            while (!stopRequested && raf.read(buffer).also { bytesRead = it } > 0) {
                callback.audioAvailable(buffer, 0, bytesRead)
            }
        }
        return true
    }
}
