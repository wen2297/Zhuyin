package com.zhuyin9grid.ime

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

enum class TranslateDirection(
    val label: String,
    val sourceLang: String,
    val targetLang: String
) {
    ZH_TO_EN("中→英", TranslateLanguage.CHINESE, TranslateLanguage.ENGLISH),
    EN_TO_ZH("英→中", TranslateLanguage.ENGLISH, TranslateLanguage.CHINESE),
    ZH_TO_JA("中→日", TranslateLanguage.CHINESE, TranslateLanguage.JAPANESE)
}

/**
 * On-demand free offline translator powered by Google ML Kit Translate.
 *
 * Translators are instantiated lazily only when the user taps Translate, ensuring zero
 * typing latency and zero background battery usage during normal input.
 */
class OfflineTranslateHelper {
    private val translators = HashMap<TranslateDirection, Translator>()
    private val downloadedDirections = HashSet<TranslateDirection>()

    private fun getOrCreateTranslator(direction: TranslateDirection): Translator {
        return translators.getOrPut(direction) {
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(direction.sourceLang)
                .setTargetLanguage(direction.targetLang)
                .build()
            Translation.getClient(options)
        }
    }

    fun translate(
        direction: TranslateDirection,
        sourceText: String,
        onDownloadingModel: () -> Unit,
        onSuccess: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        val trimmed = sourceText.trim()
        if (trimmed.isEmpty()) {
            onError("目前輸入框無可翻譯的文字")
            return
        }

        val translator = getOrCreateTranslator(direction)
        if (direction !in downloadedDirections) {
            onDownloadingModel()
        }

        val conditions = DownloadConditions.Builder().build()
        translator.downloadModelIfNeeded(conditions)
            .addOnSuccessListener {
                downloadedDirections.add(direction)
                translator.translate(trimmed)
                    .addOnSuccessListener { translated ->
                        onSuccess(translated)
                    }
                    .addOnFailureListener { err ->
                        onError(err.localizedMessage ?: "離線翻譯失敗")
                    }
            }
            .addOnFailureListener { err ->
                onError(err.localizedMessage ?: "離線語言包下載失敗，請確認網路連線")
            }
    }

    fun release() {
        for (translator in translators.values) {
            runCatching { translator.close() }
        }
        translators.clear()
        downloadedDirections.clear()
    }
}
