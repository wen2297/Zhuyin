package com.zhuyin9grid.ime

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.util.concurrent.Executors

/**
 * On-device-only voice dictation （講話直接變文字，本機辨識優先）.
 *
 * Privacy contract: recognition runs through
 * [SpeechRecognizer.createOnDeviceSpeechRecognizer] with
 * EXTRA_PREFER_OFFLINE, and there is deliberately NO fallback to the
 * regular (potentially cloud) recognizer. If on-device recognition or
 * the zh-TW on-device language model is unavailable, dictation stops
 * with an explicit message instead of silently sending audio out.
 *
 * Lazy: nothing here is created until the user taps the mic button, so
 * the typing path pays zero cost when voice is unused.
 */
class VoiceDictationController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit
) {
    private var recognizer: SpeechRecognizer? = null

    var isListening: Boolean = false
        private set

    private fun setListening(value: Boolean) {
        if (isListening != value) {
            isListening = value
            onListeningChanged(value)
        }
    }

    private fun buildIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, LANGUAGE_TAG)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // Ask the on-device engine for punctuation/formatting when it
            // supports it (API 33+); engines without it simply ignore it,
            // in which case the text arrives without punctuation.
            if (Build.VERSION.SDK_INT >= 33) {
                putExtra(RecognizerIntent.EXTRA_ENABLE_FORMATTING, true)
            }
        }

    // API 31/33 calls below are guarded by SDK_INT checks at runtime.
    @android.annotation.SuppressLint("NewApi")
    fun start() {
        if (isListening) {
            stop()
            return
        }
        if (Build.VERSION.SDK_INT < 31 ||
            !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            onError("這台手機沒有本機語音辨識，為了不把聲音送上雲端，語音輸入停用")
            return
        }
        val sr = try {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } catch (e: Exception) {
            onError("本機語音辨識無法啟動，不會改用雲端辨識")
            return
        }
        recognizer?.destroy()
        recognizer = sr
        sr.setRecognitionListener(listener)
        if (Build.VERSION.SDK_INT >= 33) {
            // Verify the zh-TW on-device model exists before listening;
            // if it is downloadable, trigger the model download (model
            // only -- audio never leaves the phone) and ask to retry.
            val executor = Executors.newSingleThreadExecutor()
            sr.checkRecognitionSupport(
                buildIntent(),
                executor,
                object : android.speech.RecognitionSupportCallback {
                    override fun onSupportResult(support: android.speech.RecognitionSupport) {
                        // installed = model ready on device; supported =
                        // on-device model exists but may need downloading.
                        val installed = support.installedOnDeviceLanguages
                        val downloadable = support.supportedOnDeviceLanguages +
                            support.pendingOnDeviceLanguages
                        when {
                            installed.any { it.equals(LANGUAGE_TAG, true) ||
                                it.startsWith("zh", true) } -> beginListening(sr)
                            downloadable.any { it.equals(LANGUAGE_TAG, true) ||
                                it.startsWith("zh", true) } -> {
                                sr.triggerModelDownload(buildIntent())
                                onError("正在下載本機中文語音模型，下載完再按一次麥克風")
                                destroy()
                            }
                            else -> {
                                onError("本機辨識不支援中文（zh-TW），不會改用雲端辨識")
                                destroy()
                            }
                        }
                    }

                    override fun onError(error: Int) {
                        // Support check itself failed; try listening anyway
                        // on the on-device recognizer (still no cloud path),
                        // the listener will surface a real error if any.
                        beginListening(sr)
                    }
                }
            )
        } else {
            beginListening(sr)
        }
    }

    // RECORD_AUDIO is checked by the IME service before start() is
    // called; without it the user is routed to the permission request.
    @android.annotation.SuppressLint("MissingPermission")
    private fun beginListening(sr: SpeechRecognizer) {
        // SpeechRecognizer must be driven from the main thread; the
        // support callback may arrive on the executor thread.
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (recognizer !== sr) return@post
            try {
                sr.startListening(buildIntent())
                setListening(true)
            } catch (e: Exception) {
                onError("本機語音辨識無法啟動，不會改用雲端辨識")
                destroy()
            }
        }
    }

    fun stop() {
        recognizer?.stopListening()
        setListening(false)
    }

    fun cancel() {
        recognizer?.cancel()
        setListening(false)
    }

    fun destroy() {
        recognizer?.destroy()
        recognizer = null
        setListening(false)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            setListening(true)
        }

        override fun onBeginningOfSpeech() = Unit
        override fun onRmsChanged(rmsdB: Float) = Unit
        override fun onBufferReceived(buffer: ByteArray?) = Unit
        override fun onEndOfSpeech() {
            setListening(false)
        }

        override fun onError(error: Int) {
            setListening(false)
            onError(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "沒聽清楚，再按一次麥克風試試"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                        "麥克風權限未開啟，請到輸入法設定開啟"
                    SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
                        "本機辨識不支援中文（zh-TW），不會改用雲端辨識"
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "語音辨識忙碌中，稍等再試"
                    else -> "本機語音辨識出錯（代碼 $error），不會改用雲端辨識"
                }
            )
        }

        override fun onResults(results: Bundle?) {
            setListening(false)
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) onFinal(text)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                ?.trim()
                .orEmpty()
            if (text.isNotEmpty()) onPartial(text)
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    companion object {
        const val LANGUAGE_TAG = "zh-TW"
    }
}
