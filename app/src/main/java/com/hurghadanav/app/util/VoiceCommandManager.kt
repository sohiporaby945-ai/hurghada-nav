package com.hurghadanav.app.util

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Clean, reliable Push-to-Talk Voice Command & Voice Search engine (zero beep loops, zero idle battery drain).
 * Tap Mic once -> say:
 *   - "مطب" / "سجل مطب" -> logs bump immediately
 *   - "وديني <مكان>" / "بحث <مكان>" / "<اسم المكان>" -> searches & routes immediately
 *   - "إلغاء الطريق" -> cancels current route
 */
class VoiceCommandManager(
    private val context: Context,
    private val onListeningStateChanged: (active: Boolean, liveBannerText: String?) -> Unit,
    private val onBumpCommand: () -> Unit,
    private val onSearchCommand: (query: String?) -> Unit,
    private val onCloseSearchCommand: () -> Unit,
    private val onCancelRouteCommand: () -> Unit,
    private val onSearchDictationPartial: (text: String) -> Unit,
    private val onSearchDictationResult: (text: String) -> Unit,
    private val onStatusMessage: (String) -> Unit
) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    var isListening: Boolean = false
        private set
    private var isSearchDialogMode: Boolean = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(context)

    fun startMapVoiceCommand() {
        if (!isAvailable()) {
            onStatusMessage("التعرف على الصوت مش متاح على الجهاز (ثبّت تطبيق Google)")
            return
        }
        if (isListening) {
            stop()
            return
        }
        isSearchDialogMode = false
        startSingleShotInternal("🔴 اتكلم: قول «مطب» أو «وديني + المكان» أو «بحث»")
    }

    fun startSearchDictation() {
        if (!isAvailable()) {
            onStatusMessage("التعرف على الصوت مش متاح على الجهاز")
            return
        }
        isSearchDialogMode = true
        startSingleShotInternal("🔴 اتكلم دلوقتي وقول اسم المكان...")
    }

    fun stop() {
        isListening = false
        recreateRecognizerCleanly()
        onListeningStateChanged(false, null)
    }

    fun destroy() {
        isListening = false
        mainHandler.removeCallbacksAndMessages(null)
        recreateRecognizerCleanly()
    }

    private fun recreateRecognizerCleanly() {
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) { }
        recognizer = null
    }

    private fun startSingleShotInternal(initialBanner: String) {
        mainHandler.post {
            recreateRecognizerCleanly()
            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                    setRecognitionListener(listener)
                }
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-EG")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ar-EG")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 4)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                }
                isListening = true
                if (isSearchDialogMode) {
                    onSearchDictationPartial(initialBanner)
                } else {
                    onListeningStateChanged(true, initialBanner)
                }
                recognizer?.startListening(intent)
            } catch (_: Exception) {
                isListening = false
                recreateRecognizerCleanly()
                onListeningStateChanged(false, null)
                onStatusMessage("تعذر تشغيل المايك — جرّب تاني")
            }
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {
            if (isSearchDialogMode) {
                onSearchDictationPartial("🎙 سامعك...")
            } else {
                onListeningStateChanged(true, "🎙 سامعك...")
            }
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}

        override fun onPartialResults(partialResults: Bundle?) {
            val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            val first = matches.firstOrNull()?.trim() ?: return
            if (first.isEmpty()) return

            if (isSearchDialogMode) {
                onSearchDictationPartial("🎙 $first")
            } else {
                onListeningStateChanged(true, "🎙 $first")
                // Instant trigger if rider simply said "مطب"
                val norm = GeoMath.normalizeArabic(first)
                if (isBumpUtterance(norm)) {
                    stop()
                    onBumpCommand()
                }
            }
        }

        override fun onResults(results: Bundle?) {
            val wasSearchMode = isSearchDialogMode
            isListening = false
            recreateRecognizerCleanly()
            onListeningStateChanged(false, null)

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            val best = matches?.firstOrNull()?.trim() ?: ""
            if (best.isEmpty()) {
                onStatusMessage("مسمعتش كلام واضح — اضغط المايك وجرّب تاني")
                return
            }

            if (wasSearchMode) {
                val norm = GeoMath.normalizeArabic(best)
                if (norm == "اغلاق" || norm == "اقفل" || norm == "قفل" || norm == "كنسل") {
                    onCloseSearchCommand()
                } else {
                    onSearchDictationResult(stripSearchPrefix(best))
                }
                return
            }

            // Map-level voice command handling:
            val norm = GeoMath.normalizeArabic(best)
            when {
                isBumpUtterance(norm) -> onBumpCommand()
                norm.contains("الغاء الطريق") || norm.contains("الغي الطريق") ||
                    norm.contains("اقفل الطريق") || norm.contains("الغي المسار") ||
                    norm.contains("وقف التوجيه") -> onCancelRouteCommand()
                norm == "بحث" || norm == "ابحث" || norm == "البحث" || norm == "سيرش" -> onSearchCommand(null)
                else -> {
                    // Any place name or "بحث <مكان>" / "وديني <مكان>" opens search & routes cleanly!
                    val query = stripSearchPrefix(best)
                    onSearchCommand(query)
                }
            }
        }

        override fun onError(error: Int) {
            val wasSearchMode = isSearchDialogMode
            isListening = false
            recreateRecognizerCleanly()
            onListeningStateChanged(false, null)

            val msg = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "مسمعتش صوت — اضغط المايك واتكلم"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "اسمح بصلاحية الميكروفون أولاً"
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "البحث الصوتي محتاج نت أو تنزيل حزمة العربي أوفلاين من إعدادات Google"
                else -> "اضغط المايك وجرّب تاني"
            }
            if (wasSearchMode) {
                onSearchDictationPartial(msg)
            } else {
                onStatusMessage(msg)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun stripSearchPrefix(raw: String): String {
        val norm = GeoMath.normalizeArabic(raw)
        val prefixes = listOf(
            "ابحث عن ", "بحث عن ", "ابحث ", "بحث ", "دور على ", "دور علي ",
            "وديني ", "ودينى ", "روح ", "عايز اروح ", "اروح ", "توجيه الى ", "توجيه ل ", "توجيه "
        )
        for (pref in prefixes) {
            val idx = norm.indexOf(pref)
            if (idx >= 0) {
                val after = norm.substring(idx + pref.length).trim()
                if (after.isNotEmpty()) return after
            }
        }
        return raw.trim()
    }

    private fun isBumpUtterance(norm: String): Boolean {
        return norm == "مطب" ||
            norm.startsWith("مطب ") ||
            norm.endsWith(" مطب") ||
            norm.contains(" مطب ") ||
            norm.contains("مطبات") ||
            norm.contains("سجل مطب") ||
            norm.contains("ضيف مطب")
    }
}
