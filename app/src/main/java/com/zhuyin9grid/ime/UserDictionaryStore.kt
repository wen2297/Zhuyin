package com.zhuyin9grid.ime

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.nio.charset.StandardCharsets

data class LearnedWordItem(
    val word: String,
    val zhuyin: String,
    val count: Int,
    val lastUsedMs: Long = 0L
)

data class BigramRecord(
    val prev: String,
    val next: String,
    val count: Int,
    val lastUsedMs: Long = 0L
)

data class TrigramRecord(
    val prev2: String,
    val prev: String,
    val next: String,
    val count: Int,
    val lastUsedMs: Long = 0L
)

data class CustomPhraseItem(
    val code: String,
    val phrase: String
)

data class LexiconImportSummary(
    val addedOrUpdatedUnigrams: Int,
    val addedOrUpdatedBigrams: Int,
    val addedCustomPhrases: Int,
    val addedOrUpdatedTrigrams: Int = 0
)

/**
 * Structured persistence store for learned Unigrams, Bigrams, and user-defined custom phrases.
 *
 * Stored in `filesDir/user_lexicon.json`. Personal learning IS included in
 * Android Auto Backup: the backup rules (`data_extraction_rules.xml` &
 * `backup_rules.xml`) include this file and the IME shared preferences
 * (except the per-device touch-offset calibration) for cloud backup to the
 * user's signed-in Google Account and for device-to-device transfer, subject
 * to the system's backup settings. The IME itself has no INTERNET
 * permission; backup is performed by Android / Google Play Services, not by
 * an app server. The user can also explicitly export JSON via Storage
 * Access Framework.
 */
class UserDictionaryStore(
    private val storageFile: File,
    private val legacyPrefs: SharedPreferences? = null,
    private val onExternalMutation: (() -> Unit)? = null,
    loadSynchronously: Boolean = true
) : UserFrequencyStore {

    constructor(
        context: Context,
        onExternalMutation: (() -> Unit)? = null,
        loadSynchronously: Boolean = true
    ) : this(
        storageFile = File(context.applicationContext.filesDir, FILE_NAME),
        legacyPrefs = context.applicationContext.getSharedPreferences(LEGACY_USER_FREQ_PREFS, Context.MODE_PRIVATE),
        onExternalMutation = onExternalMutation,
        loadSynchronously = loadSynchronously
    )

    private val lock = Any()
    private val unigrams = LinkedHashMap<String, LearnedWordItem>()
    private val bigrams = LinkedHashMap<String, BigramRecord>()
    private val trigrams = LinkedHashMap<String, TrigramRecord>()
    private val customPhrases = LinkedHashMap<String, CustomPhraseItem>()
    private val demotedWords = LinkedHashMap<String, Double>()

    // prev -> bigram keys, so getBigramsAfter (called on every commit) is
    // O(matches) instead of scanning + sorting every personal bigram on the
    // caller's thread. Maintained incrementally; rebuilt on reload/import.
    private val bigramKeysByPrev = HashMap<String, MutableSet<String>>()
    private val trigramKeysByPair = HashMap<String, MutableSet<String>>()

    // Raw (undecayed) totals for share-of-context adaptive weighting:
    // a follow-up the user picks almost every time after a word should
    // outrank one picked the same number of times among many alternatives.
    private val bigramTotalsByPrev = HashMap<String, Int>()
    private val trigramTotalsByPair = HashMap<String, Int>()

    // layoutOrdinal|code -> encoded key sequence; custom phrases are matched
    // on every query, re-encoding each phrase each time was pure waste.
    private val encodedCustomCodeCache = HashMap<String, String>()

    /**
     * False while the initial disk load runs on a background thread.
     * Saves are suppressed until it completes so a partial in-memory state
     * can never overwrite the on-disk lexicon; mutations made meanwhile
     * merge with the loaded data (max-count semantics, as in import).
     */
    @Volatile
    private var initialLoadDone: Boolean = false
    private var dirtyDuringInitialLoad: Boolean = false

    init {
        if (loadSynchronously) {
            reloadFromDisk()
        } else {
            // The IME service constructs this on the main thread in
            // onCreate; parsing the personal JSON there was a startup
            // hitch that grows with the lexicon.
            LOADER_EXECUTOR.execute {
                runCatching {
                    synchronized(lock) {
                        if (initialLoadDone) return@synchronized
                        if (storageFile.isFile) {
                            val raw = storageFile.readText(StandardCharsets.UTF_8)
                            parseJsonIntoMapsLocked(raw, merge = true)
                        } else if (legacyPrefs != null) {
                            migrateLegacyPrefsLocked(legacyPrefs)
                        }
                        rebuildNgramIndexesLocked()
                        initialLoadDone = true
                        if (dirtyDuringInitialLoad) {
                            dirtyDuringInitialLoad = false
                            saveLocked()
                        }
                    }
                }.onFailure {
                    initialLoadDone = true
                }
            }
        }
    }

    override val hasUnigrams: Boolean
        get() = synchronized(lock) { unigrams.isNotEmpty() }

    override val hasBigrams: Boolean
        get() = synchronized(lock) { bigrams.isNotEmpty() }

    override val hasTrigrams: Boolean
        get() = synchronized(lock) { trigrams.isNotEmpty() }

    override val hasDemotions: Boolean
        get() = synchronized(lock) { demotedWords.isNotEmpty() }

    override fun demotionPenalty(word: String): Double = synchronized(lock) {
        demotedWords[word] ?: 0.0
    }

    override fun demoteWord(word: String, penalty: Double) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        val clamped = penalty.coerceIn(1.0, 20.0)
        synchronized(lock) {
            demotedWords[clean] = clamped
            // Remove positive personal boosts so the demoted word drops immediately
            unigrams.entries.removeIf { it.value.word == clean }
            bigrams.entries.removeIf { it.value.next == clean }
            trigrams.entries.removeIf { it.value.next == clean }
            rebuildNgramIndexesLocked()
            saveLocked()
        }
        onExternalMutation?.invoke()
    }

    override fun clearDemotion(word: String): Boolean {
        val removed = synchronized(lock) {
            val r = demotedWords.remove(word) != null
            if (r) saveLocked()
            r
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    override fun recordSelection(
        word: String,
        reading: String,
        prevWord: String?,
        isExplicitCorrection: Boolean,
        prev2Word: String?
    ) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        val weight = if (isExplicitCorrection) 2 else 1
        if (isExplicitCorrection) clearDemotion(clean)
        incrementUnigramCount(clean, reading, weight)
        if (!prevWord.isNullOrEmpty()) {
            incrementBigramCount(prevWord, clean, weight)
            if (!prev2Word.isNullOrEmpty()) {
                incrementTrigramCount(prev2Word, prevWord, clean, weight)
            }
        }
    }

    override fun deleteUserWord(word: String): Boolean {
        val clean = word.trim()
        if (clean.isEmpty()) return false
        val removed = synchronized(lock) {
            val uRemoved = unigrams.entries.removeIf { it.value.word == clean }
            val cRemoved = customPhrases.entries.removeIf { it.value.phrase == clean }
            val bRemoved = bigrams.entries.removeIf { it.value.prev == clean || it.value.next == clean }
            val tRemoved = trigrams.entries.removeIf { it.value.prev2 == clean || it.value.prev == clean || it.value.next == clean }
            val any = uRemoved || cRemoved || bRemoved || tRemoved
            if (any) {
                encodedCustomCodeCache.clear()
                rebuildNgramIndexesLocked()
                saveLocked()
            }
            any
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    override fun hasUserWord(word: String): Boolean = synchronized(lock) {
        unigrams.values.any { it.word == word } || customPhrases.values.any { it.phrase == word }
    }

    fun getDemotedWords(): Map<String, Double> = synchronized(lock) {
        LinkedHashMap(demotedWords)
    }

    override fun getUnigramCount(word: String, zhuyin: String): Int = synchronized(lock) {
        val item = unigrams[unigramKey(word, zhuyin)] ?: return@synchronized 0
        effectiveCount(item.count, item.lastUsedMs)
    }

    override fun incrementUnigramCount(word: String, zhuyin: String): Int =
        incrementUnigramCount(word, zhuyin, weight = 1)

    override fun incrementUnigramCount(word: String, zhuyin: String, weight: Int): Int {
        val w = weight.coerceIn(1, MAX_LEARNING_WEIGHT)
        return synchronized(lock) {
            val k = unigramKey(word, zhuyin)
            val existing = unigrams[k]
            val updated = (if (existing != null) {
                effectiveCount(existing.count, existing.lastUsedMs)
            } else 0) + w
            demotedWords.remove(word)
            unigrams[k] = LearnedWordItem(word, zhuyin, updated, System.currentTimeMillis())
            saveLocked()
            updated
        }
    }

    /**
     * Log-count plus a short-lived recency term: a word just used in this
     * conversation is likely to recur (topic continuity), so it gets a
     * temporary extra boost that fades within a day on top of the 30-day
     * half-life decay already applied to the count itself.
     */
    override fun personalUnigramScore(word: String, zhuyin: String): Double = synchronized(lock) {
        val item = unigrams[unigramKey(word, zhuyin)] ?: return@synchronized 0.0
        val eff = effectiveCount(item.count, item.lastUsedMs)
        if (eff <= 0) return@synchronized 0.0
        // Gentle curve: one accidental tap cannot hijack core words.
        var score = gentleUnigramScore(eff.toDouble())
        if (eff >= 2.0 && item.lastUsedMs > 0L) {
            val ageMs = System.currentTimeMillis() - item.lastUsedMs
            score += when {
                ageMs in 0 until RECENCY_10_MIN_MS -> 0.35
                ageMs in 0 until RECENCY_1_HOUR_MS -> 0.18
                ageMs in 0 until RECENCY_1_DAY_MS -> 0.07
                else -> 0.0
            }
        }
        score
    }

    override fun personalCompletions(
        minCount: Int,
        limit: Int
    ): List<Triple<String, String, Int>> = synchronized(lock) {
        unigrams.values
            .map { Triple(it.word, it.zhuyin, effectiveCount(it.count, it.lastUsedMs)) }
            .filter { it.third >= minCount }
            .sortedByDescending { it.third }
            .take(limit)
    }

    override fun getBigramCount(prevWord: String, nextWord: String): Int = synchronized(lock) {
        val item = bigrams[bigramKey(prevWord, nextWord)] ?: return@synchronized 0
        effectiveCount(item.count, item.lastUsedMs)
    }

    override fun incrementBigramCount(prevWord: String, nextWord: String): Int =
        incrementBigramCount(prevWord, nextWord, weight = 1)

    override fun incrementBigramCount(prevWord: String, nextWord: String, weight: Int): Int {
        val w = weight.coerceIn(1, MAX_LEARNING_WEIGHT)
        return synchronized(lock) {
            val k = bigramKey(prevWord, nextWord)
            val existing = bigrams[k]
            val updated = (if (existing != null) {
                effectiveCount(existing.count, existing.lastUsedMs)
            } else 0) + w
            bigrams[k] = BigramRecord(prevWord, nextWord, updated, System.currentTimeMillis())
            if (existing == null) {
                bigramKeysByPrev.getOrPut(prevWord) { HashSet() }.add(k)
            }
            bigramTotalsByPrev[prevWord] = (bigramTotalsByPrev[prevWord] ?: 0) + w
            saveLocked()
            updated
        }
    }

    /**
     * Adaptive personal bigram weight: log-count scaled by how dominant
     * this follow-up is among everything the user has typed after
     * [prevWord] (share in 0..1, Laplace-smoothed). Multiplier ranges
     * 0.85 (one of many alternatives) to ~1.55 (near-deterministic habit),
     * so consistent personal collocations strengthen with use while
     * diffuse ones stay close to the old fixed-weight behaviour.
     */
    override fun personalBigramScore(prevWord: String, nextWord: String): Double = synchronized(lock) {
        val item = bigrams[bigramKey(prevWord, nextWord)] ?: return@synchronized 0.0
        val eff = effectiveCount(item.count, item.lastUsedMs)
        if (eff <= 0) return@synchronized 0.0
        val total = bigramTotalsByPrev[prevWord] ?: eff
        val share = eff.toDouble() / (total + 2.0)
        kotlin.math.ln(1.0 + eff) * (0.85 + 0.7 * share)
    }

    override fun getBigramsAfter(prevWord: String, limit: Int): List<Pair<String, Int>> = synchronized(lock) {
        if (prevWord.isEmpty()) return emptyList()
        val keys = bigramKeysByPrev[prevWord] ?: return emptyList()
        keys.mapNotNull { bigrams[it] }
            .sortedByDescending { it.count }
            .take(limit)
            .map { it.next to it.count }
    }

    override fun getTrigramCount(prev2Word: String, prevWord: String, nextWord: String): Int =
        synchronized(lock) {
            val item = trigrams[trigramKey(prev2Word, prevWord, nextWord)]
                ?: return@synchronized 0
            effectiveCount(item.count, item.lastUsedMs)
        }

    override fun incrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int
    ): Int {
        if (prev2Word.isEmpty() || prevWord.isEmpty() || nextWord.isEmpty()) return 0
        val w = weight.coerceIn(1, MAX_LEARNING_WEIGHT)
        return synchronized(lock) {
            val k = trigramKey(prev2Word, prevWord, nextWord)
            val existing = trigrams[k]
            val updated = (if (existing != null) {
                effectiveCount(existing.count, existing.lastUsedMs)
            } else 0) + w
            trigrams[k] = TrigramRecord(
                prev2Word, prevWord, nextWord, updated, System.currentTimeMillis()
            )
            val pairKey = trigramPairKey(prev2Word, prevWord)
            if (existing == null) {
                trigramKeysByPair.getOrPut(pairKey) { HashSet() }.add(k)
            }
            trigramTotalsByPair[pairKey] = (trigramTotalsByPair[pairKey] ?: 0) + w
            evictTrigramsIfNeededLocked()
            saveLocked()
            updated
        }
    }

    /** Evicts lowest-count / oldest trigrams if [trigrams] exceeds [MAX_TRIGRAMS]. */
    private fun evictTrigramsIfNeededLocked() {
        if (trigrams.size <= MAX_TRIGRAMS) return
        val toRemove = trigrams.size - MAX_TRIGRAMS
        val victims = trigrams.entries
            .sortedWith(compareBy<Map.Entry<String, TrigramRecord>> { it.value.count }.thenBy { it.value.lastUsedMs })
            .take(toRemove)
            .map { it.key }
        for (k in victims) {
            trigrams.remove(k)
        }
        rebuildNgramIndexesLocked()
    }

    /** Same share-adaptive scaling as [personalBigramScore], per word pair. */
    override fun personalTrigramScore(prev2Word: String, prevWord: String, nextWord: String): Double =
        synchronized(lock) {
            if (demotedWords.containsKey(nextWord)) return@synchronized 0.0
            val item = trigrams[trigramKey(prev2Word, prevWord, nextWord)]
                ?: return@synchronized 0.0
            val eff = effectiveCount(item.count, item.lastUsedMs)
            if (eff <= 0) return@synchronized 0.0
            val total = trigramTotalsByPair[trigramPairKey(prev2Word, prevWord)] ?: eff
            val share = eff.toDouble() / (total + 2.0)
            kotlin.math.ln(1.0 + eff) * (0.9 + 0.6 * share)
        }

    override fun getTrigramsAfter(
        prev2Word: String,
        prevWord: String,
        limit: Int
    ): List<Pair<String, Int>> = synchronized(lock) {
        if (prev2Word.isEmpty() || prevWord.isEmpty()) return emptyList()
        val keys = trigramKeysByPair[trigramPairKey(prev2Word, prevWord)]
            ?: return emptyList()
        keys.mapNotNull { trigrams[it] }
            .sortedByDescending { it.count }
            .take(limit)
            .map { it.next to it.count }
    }

    fun totalTrigramCount(): Int = synchronized(lock) { trigrams.size }

    fun reloadFromDisk() {
        synchronized(lock) {
            initialLoadDone = true
            unigrams.clear()
            bigrams.clear()
            trigrams.clear()
            customPhrases.clear()
            encodedCustomCodeCache.clear()

            if (storageFile.isFile) {
                runCatching {
                    val raw = storageFile.readText(StandardCharsets.UTF_8)
                    parseJsonIntoMapsLocked(raw, merge = false)
                }
            } else if (legacyPrefs != null) {
                migrateLegacyPrefsLocked(legacyPrefs)
            }
            rebuildNgramIndexesLocked()
            Unit
        }
    }

    /** Caller must hold [lock]. Rebuilds prev/pair indexes and share totals. */
    private fun rebuildNgramIndexesLocked() {
        bigramKeysByPrev.clear()
        bigramTotalsByPrev.clear()
        for ((k, rec) in bigrams) {
            bigramKeysByPrev.getOrPut(rec.prev) { HashSet() }.add(k)
            bigramTotalsByPrev[rec.prev] = (bigramTotalsByPrev[rec.prev] ?: 0) + rec.count
        }
        trigramKeysByPair.clear()
        trigramTotalsByPair.clear()
        for ((k, rec) in trigrams) {
            val pairKey = trigramPairKey(rec.prev2, rec.prev)
            trigramKeysByPair.getOrPut(pairKey) { HashSet() }.add(k)
            trigramTotalsByPair[pairKey] = (trigramTotalsByPair[pairKey] ?: 0) + rec.count
        }
    }

    fun getTopLearnedWords(limit: Int = 30): List<LearnedWordItem> = synchronized(lock) {
        unigrams.values
            .sortedWith(compareByDescending<LearnedWordItem> { it.count }.thenBy { it.word })
            .take(limit)
    }

    fun getCustomPhrases(): List<CustomPhraseItem> = synchronized(lock) {
        customPhrases.values.toList()
    }

    fun totalLearnedWordCount(): Int = synchronized(lock) { unigrams.size }

    fun totalBigramCount(): Int = synchronized(lock) { bigrams.size }

    fun totalCustomPhraseCount(): Int = synchronized(lock) { customPhrases.size }

    fun totalRecordCount(): Int = synchronized(lock) { unigrams.size + customPhrases.size }

    fun addCustomPhrase(rawCode: String, rawPhrase: String): Boolean {
        val code = rawCode.trim()
        val phrase = rawPhrase.trim()
        if (code.isEmpty() || phrase.isEmpty()) return false

        val changed = synchronized(lock) {
            val k = customKey(code, phrase)
            val existed = customPhrases.containsKey(k)
            customPhrases[k] = CustomPhraseItem(code, phrase)
            // If the code is valid Zhuyin, also boost unigram frequency so it rises immediately
            if (code.all { ZhuyinLayout.isValidBopomofoChar(it) }) {
                val uk = unigramKey(phrase, code)
                val existingCount = unigrams[uk]?.count ?: 0
                if (existingCount < 5) {
                    unigrams[uk] = LearnedWordItem(phrase, code, 5)
                }
            }
            encodedCustomCodeCache.clear()
            saveLocked()
            !existed
        }
        onExternalMutation?.invoke()
        return changed
    }

    fun removeLearnedWord(word: String, zhuyin: String): Boolean {
        val removed = synchronized(lock) {
            val res = unigrams.remove(unigramKey(word, zhuyin)) != null
            if (res) {
                // Also prune n-grams referencing a word that has no remaining learned entries
                val wordStillExists = unigrams.values.any { it.word == word }
                if (!wordStillExists) {
                    val iter = bigrams.entries.iterator()
                    while (iter.hasNext()) {
                        val b = iter.next().value
                        if (b.prev == word || b.next == word) {
                            iter.remove()
                        }
                    }
                    val triIter = trigrams.entries.iterator()
                    while (triIter.hasNext()) {
                        val t = triIter.next().value
                        if (t.prev2 == word || t.prev == word || t.next == word) {
                            triIter.remove()
                        }
                    }
                    rebuildNgramIndexesLocked()
                }
                saveLocked()
            }
            res
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    override fun decrementUnigramCount(word: String, zhuyin: String, weight: Int): Boolean {
        if (word.isEmpty() || weight <= 0) return false
        return synchronized(lock) {
            val k = unigramKey(word, zhuyin)
            val item = unigrams[k] ?: return@synchronized false
            val nextCount = effectiveCount(item.count, item.lastUsedMs) - weight
            if (nextCount <= 0) {
                unigrams.remove(k)
            } else {
                unigrams[k] = item.copy(count = nextCount)
            }
            saveLocked()
            true
        }
    }

    override fun decrementBigramCount(prevWord: String, nextWord: String, weight: Int): Boolean {
        if (prevWord.isEmpty() || nextWord.isEmpty() || weight <= 0) return false
        return synchronized(lock) {
            val k = bigramKey(prevWord, nextWord)
            val item = bigrams[k] ?: return@synchronized false
            val nextCount = effectiveCount(item.count, item.lastUsedMs) - weight
            if (nextCount <= 0) {
                bigrams.remove(k)
                bigramKeysByPrev[prevWord]?.remove(k)
                if (bigramKeysByPrev[prevWord]?.isEmpty() == true) {
                    bigramKeysByPrev.remove(prevWord)
                }
            } else {
                bigrams[k] = item.copy(count = nextCount)
            }
            val prevTotal = bigramTotalsByPrev[prevWord] ?: weight
            val newTotal = prevTotal - weight
            if (newTotal <= 0) {
                bigramTotalsByPrev.remove(prevWord)
            } else {
                bigramTotalsByPrev[prevWord] = newTotal
            }
            saveLocked()
            true
        }
    }

    override fun decrementTrigramCount(
        prev2Word: String,
        prevWord: String,
        nextWord: String,
        weight: Int
    ): Boolean {
        if (prev2Word.isEmpty() || prevWord.isEmpty() || nextWord.isEmpty() || weight <= 0) return false
        return synchronized(lock) {
            val k = trigramKey(prev2Word, prevWord, nextWord)
            val item = trigrams[k] ?: return@synchronized false
            val nextCount = effectiveCount(item.count, item.lastUsedMs) - weight
            val pairKey = trigramPairKey(prev2Word, prevWord)
            if (nextCount <= 0) {
                trigrams.remove(k)
                trigramKeysByPair[pairKey]?.remove(k)
                if (trigramKeysByPair[pairKey]?.isEmpty() == true) {
                    trigramKeysByPair.remove(pairKey)
                }
            } else {
                trigrams[k] = item.copy(count = nextCount)
            }
            val prevTotal = trigramTotalsByPair[pairKey] ?: weight
            val newTotal = prevTotal - weight
            if (newTotal <= 0) {
                trigramTotalsByPair.remove(pairKey)
            } else {
                trigramTotalsByPair[pairKey] = newTotal
            }
            saveLocked()
            true
        }
    }

    /**
     * Rolls back the most recent learning increment caused by a mis-selected candidate:
     * decrements the unigram count (by [zhuyin] if provided, else the most recently used
     * entry for [word]) and the `(prevWord, word)` bigram count by [weight], removing entries
     * whose count reaches zero.
     */
    fun rollbackRecentLearn(
        word: String,
        prevWord: String?,
        zhuyin: String? = null,
        weight: Int = 1
    ): Boolean {
        if (word.isEmpty() || weight <= 0) return false
        val changed = synchronized(lock) {
            var didChange = false

            // 1. Roll back unigram
            val targetUniKey = if (!zhuyin.isNullOrEmpty()) {
                val exact = unigramKey(word, zhuyin)
                if (unigrams.containsKey(exact)) exact else null
            } else {
                unigrams.entries
                    .filter { it.value.word == word }
                    .maxByOrNull { it.value.lastUsedMs }
                    ?.key
            }
            if (targetUniKey != null) {
                val item = unigrams[targetUniKey]
                if (item != null) {
                    val nextCount = effectiveCount(item.count, item.lastUsedMs) - weight
                    if (nextCount <= 0) {
                        unigrams.remove(targetUniKey)
                    } else {
                        unigrams[targetUniKey] = item.copy(count = nextCount)
                    }
                    didChange = true
                }
            }

            // 2. Roll back bigram if prevWord was recorded
            if (!prevWord.isNullOrEmpty()) {
                val bKey = bigramKey(prevWord, word)
                val bItem = bigrams[bKey]
                if (bItem != null) {
                    val nextCount = effectiveCount(bItem.count, bItem.lastUsedMs) - weight
                    if (nextCount <= 0) {
                        bigrams.remove(bKey)
                        bigramKeysByPrev[prevWord]?.remove(bKey)
                        if (bigramKeysByPrev[prevWord]?.isEmpty() == true) {
                            bigramKeysByPrev.remove(prevWord)
                        }
                    } else {
                        bigrams[bKey] = bItem.copy(count = nextCount)
                    }
                    val prevTotal = bigramTotalsByPrev[prevWord] ?: weight
                    val newTotal = prevTotal - weight
                    if (newTotal <= 0) {
                        bigramTotalsByPrev.remove(prevWord)
                    } else {
                        bigramTotalsByPrev[prevWord] = newTotal
                    }
                    didChange = true
                }
            }

            if (didChange) {
                saveLocked()
            }
            didChange
        }
        return changed
    }

    /** Deletes every learned unigram, personal n-gram and custom phrase. */
    fun clearAllLearning() {
        synchronized(lock) {
            unigrams.clear()
            bigrams.clear()
            trigrams.clear()
            customPhrases.clear()
            demotedWords.clear()
            encodedCustomCodeCache.clear()
            rebuildNgramIndexesLocked()
            saveLocked()
        }
        onExternalMutation?.invoke()
    }

    fun removeCustomPhrase(code: String, phrase: String): Boolean {
        val removed = synchronized(lock) {
            val res = customPhrases.remove(customKey(code, phrase)) != null
            if (res) {
                encodedCustomCodeCache.clear()
                saveLocked()
            }
            res
        }
        if (removed) onExternalMutation?.invoke()
        return removed
    }

    /**
     * Finds custom phrases matching either exact code/Zhuyin or the current T9 key sequence.
     */
    fun findMatchingCustomPhrases(
        keyCodeSequence: String,
        layout: ZhuyinLayoutPreset,
        limit: Int = 6
    ): List<CustomPhraseItem> = synchronized(lock) {
        if (customPhrases.isEmpty() || keyCodeSequence.isEmpty()) return emptyList()
        val matches = ArrayList<CustomPhraseItem>(limit)
        for (item in customPhrases.values) {
            val encoded = encodedCustomCodeCache.getOrPut("${layout.ordinal}|${item.code}") {
                if (item.code.all { ZhuyinLayout.isValidBopomofoChar(it) }) {
                    layout.encodeZhuyin(item.code)
                } else {
                    item.code
                }
            }
            if (encoded == keyCodeSequence) {
                matches.add(item)
                if (matches.size >= limit) break
            }
        }
        matches
    }

    /** Writes any debounced save immediately (call on shutdown / in tests). */
    fun flushPendingSave() {
        if (!initialLoadDone) return
        val json = synchronized(lock) {
            saveScheduled = false
            buildJsonLocked()
        }
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            tmp.writeText(json, StandardCharsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(json, StandardCharsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun exportToJson(): String = synchronized(lock) {
        buildJsonLocked()
    }

    fun importFromJson(json: String): LexiconImportSummary {
        val summary = synchronized(lock) {
            val res = parseJsonIntoMapsLocked(json, merge = true)
            rebuildNgramIndexesLocked()
            encodedCustomCodeCache.clear()
            saveLocked()
            res
        }
        onExternalMutation?.invoke()
        return summary
    }

    private fun migrateLegacyPrefsLocked(prefs: SharedPreferences) {
        var migrated = false
        for ((key, value) in prefs.all) {
            val count = value as? Int ?: continue
            if (count <= 0) continue
            when {
                key.startsWith("U|") -> {
                    val parts = key.split('|')
                    if (parts.size == 3 && parts[1].isNotEmpty() && parts[2].isNotEmpty()) {
                        unigrams[unigramKey(parts[1], parts[2])] = LearnedWordItem(parts[1], parts[2], count)
                        migrated = true
                    }
                }

                key.startsWith("B|") -> {
                    val body = key.removePrefix("B|")
                    val idx = body.indexOf('>')
                    if (idx > 0 && idx < body.lastIndex) {
                        val prev = body.substring(0, idx)
                        val next = body.substring(idx + 1)
                        bigrams[bigramKey(prev, next)] = BigramRecord(prev, next, count)
                        migrated = true
                    }
                }
            }
        }
        if (migrated) {
            saveLocked()
        }
    }

    /**
     * Learned counts decay with a 30-day half-life so stale habits and
     * one-off mis-selections fade instead of dominating forever.
     * Items without a timestamp (legacy/imported) are treated as fresh.
     */
    private fun effectiveCount(count: Int, lastUsedMs: Long): Int {
        if (count <= 0 || lastUsedMs <= 0L) return count
        val ageMs = System.currentTimeMillis() - lastUsedMs
        if (ageMs <= 0L) return count
        val decayed = count * Math.pow(0.5, ageMs.toDouble() / DECAY_HALF_LIFE_MS)
        return Math.round(decayed).toInt()
    }

    private val saveExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        // Below-normal priority: a debounced JSON rewrite must never compete
        // with the keystroke query / first frame for CPU.
        Thread(r, "user-lexicon-save").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY + 1
        }
    }
    @Volatile
    private var saveScheduled = false

    /**
     * Debounced background persistence: selection used to rewrite the whole
     * JSON synchronously on every commit. Now writes coalesce (500 ms) on a
     * background thread; in-memory state is always authoritative.
     */
    private fun saveLocked() {
        if (!initialLoadDone) {
            dirtyDuringInitialLoad = true
            return
        }
        if (saveScheduled) return
        saveScheduled = true
        saveExecutor.execute {
            Thread.sleep(SAVE_DEBOUNCE_MS)
            val json = synchronized(lock) {
                saveScheduled = false
                buildJsonLocked()
            }
            runCatching {
                storageFile.parentFile?.mkdirs()
                val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
                tmp.writeText(json, StandardCharsets.UTF_8)
                if (!tmp.renameTo(storageFile)) {
                    storageFile.writeText(json, StandardCharsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    private fun buildJsonLocked(): String {
        val sb = StringBuilder(1024)
        sb.append("{\n")
        sb.append("  \"version\": ").append(SCHEMA_VERSION).append(",\n")

        sb.append("  \"unigrams\": [\n")
        val uniList = unigrams.values.sortedByDescending { it.count }
        uniList.forEachIndexed { i, item ->
            sb.append("    {\"word\": \"").append(escapeJson(item.word))
                .append("\", \"zhuyin\": \"").append(escapeJson(item.zhuyin))
                .append("\", \"count\": ").append(item.count)
                .append(", \"ts\": ").append(item.lastUsedMs).append("}")
            if (i < uniList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")

        sb.append("  \"bigrams\": [\n")
        val biList = bigrams.values.sortedByDescending { it.count }
        biList.forEachIndexed { i, item ->
            sb.append("    {\"prev\": \"").append(escapeJson(item.prev))
                .append("\", \"next\": \"").append(escapeJson(item.next))
                .append("\", \"count\": ").append(item.count)
                .append(", \"ts\": ").append(item.lastUsedMs).append("}")
            if (i < biList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")

        // Schema v2 addition. Same file as unigrams/bigrams, so the existing
        // backup exclusion (file domain not included in backup rules) covers
        // trigrams too; older builds simply ignore the unknown array.
        sb.append("  \"trigrams\": [\n")
        val triList = trigrams.values.sortedByDescending { it.count }
        triList.forEachIndexed { i, item ->
            sb.append("    {\"prev2\": \"").append(escapeJson(item.prev2))
                .append("\", \"prev\": \"").append(escapeJson(item.prev))
                .append("\", \"next\": \"").append(escapeJson(item.next))
                .append("\", \"count\": ").append(item.count)
                .append(", \"ts\": ").append(item.lastUsedMs).append("}")
            if (i < triList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")

        sb.append("  \"customPhrases\": [\n")
        val customList = customPhrases.values.toList()
        customList.forEachIndexed { i, item ->
            sb.append("    {\"code\": \"").append(escapeJson(item.code))
                .append("\", \"phrase\": \"").append(escapeJson(item.phrase)).append("\"}")
            if (i < customList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")
        sb.append("  \"demotedWords\": [\n")
        val demotedList = demotedWords.entries.toList()
        demotedList.forEachIndexed { i, (word, pen) ->
            sb.append("    {\"word\": \"").append(escapeJson(word))
                .append("\", \"penalty\": ").append(pen).append("}")
            if (i < demotedList.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ]\n")
        sb.append("}\n")
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseJsonIntoMapsLocked(json: String, merge: Boolean): LexiconImportSummary {
        val root = SimpleJsonParser(json).parseObject()
        var uniUpdated = 0
        var biUpdated = 0
        var triUpdated = 0
        var customAdded = 0

        val uniArray = root["unigrams"] as? List<Any?>
        if (uniArray != null) {
            for (elem in uniArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val word = (obj["word"] as? String)?.trim().orEmpty()
                val zhuyin = (obj["zhuyin"] as? String)?.trim().orEmpty()
                val count = (obj["count"] as? Number)?.toInt() ?: 0
                val ts = (obj["ts"] as? Number)?.toLong() ?: 0L
                if (word.isEmpty() || zhuyin.isEmpty() || count <= 0) continue

                val k = unigramKey(word, zhuyin)
                val prev = unigrams[k]?.count ?: 0
                val mergedCount = if (merge) maxOf(prev, count) else count
                if (mergedCount != prev || !unigrams.containsKey(k)) {
                    unigrams[k] = LearnedWordItem(word, zhuyin, mergedCount, ts)
                    uniUpdated++
                }
            }
        }

        val biArray = root["bigrams"] as? List<Any?>
        if (biArray != null) {
            for (elem in biArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val prevWord = (obj["prev"] as? String)?.trim().orEmpty()
                val nextWord = (obj["next"] as? String)?.trim().orEmpty()
                val count = (obj["count"] as? Number)?.toInt() ?: 0
                val ts = (obj["ts"] as? Number)?.toLong() ?: 0L
                if (prevWord.isEmpty() || nextWord.isEmpty() || count <= 0) continue

                val k = bigramKey(prevWord, nextWord)
                val prevCount = bigrams[k]?.count ?: 0
                val mergedCount = if (merge) maxOf(prevCount, count) else count
                if (mergedCount != prevCount || !bigrams.containsKey(k)) {
                    bigrams[k] = BigramRecord(prevWord, nextWord, mergedCount, ts)
                    biUpdated++
                }
            }
        }

        val triArray = root["trigrams"] as? List<Any?>
        if (triArray != null) {
            for (elem in triArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val prev2Word = (obj["prev2"] as? String)?.trim().orEmpty()
                val prevWord = (obj["prev"] as? String)?.trim().orEmpty()
                val nextWord = (obj["next"] as? String)?.trim().orEmpty()
                val count = (obj["count"] as? Number)?.toInt() ?: 0
                val ts = (obj["ts"] as? Number)?.toLong() ?: 0L
                if (prev2Word.isEmpty() || prevWord.isEmpty() ||
                    nextWord.isEmpty() || count <= 0
                ) continue

                val k = trigramKey(prev2Word, prevWord, nextWord)
                val prevCount = trigrams[k]?.count ?: 0
                val mergedCount = if (merge) maxOf(prevCount, count) else count
                if (mergedCount != prevCount || !trigrams.containsKey(k)) {
                    trigrams[k] = TrigramRecord(prev2Word, prevWord, nextWord, mergedCount, ts)
                    triUpdated++
                }
            }
        }

        val customArray = root["customPhrases"] as? List<Any?>
        if (customArray != null) {
            for (elem in customArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val code = (obj["code"] as? String)?.trim().orEmpty()
                val phrase = (obj["phrase"] as? String)?.trim().orEmpty()
                if (code.isEmpty() || phrase.isEmpty()) continue

                val k = customKey(code, phrase)
                if (!customPhrases.containsKey(k)) {
                    customPhrases[k] = CustomPhraseItem(code, phrase)
                    customAdded++
                }
            }
        }

        val demotedArray = root["demotedWords"] as? List<Any?>
        if (demotedArray != null) {
            for (elem in demotedArray) {
                val obj = elem as? Map<String, Any?> ?: continue
                val word = (obj["word"] as? String)?.trim().orEmpty()
                val pen = (obj["penalty"] as? Number)?.toDouble() ?: UnifiedLogProb.DEMOTION_PENALTY
                if (word.isEmpty()) continue
                if (!merge || !demotedWords.containsKey(word)) {
                    demotedWords[word] = pen.coerceIn(1.0, 20.0)
                }
            }
        }

        evictTrigramsIfNeededLocked()
        return LexiconImportSummary(uniUpdated, biUpdated, customAdded, triUpdated)
    }

    private fun unigramKey(word: String, zhuyin: String): String = "$word\u001F$zhuyin"
    private fun bigramKey(prev: String, next: String): String = "$prev\u001F$next"
    private fun trigramKey(prev2: String, prev: String, next: String): String =
        "$prev2\u001F$prev\u001F$next"
    private fun trigramPairKey(prev2: String, prev: String): String = "$prev2\u001F$prev"
    private fun customKey(code: String, phrase: String): String = "$code\u001F$phrase"

    companion object {
        const val FILE_NAME = "user_lexicon.json"
        const val DEFAULT_EXPORT_FILENAME = "zhuyin9grid_lexicon_backup.json"
        const val MAX_TRIGRAMS = 2_000
        private const val SCHEMA_VERSION = 2
        private const val LEGACY_USER_FREQ_PREFS = "zhuyin9grid_user_freq"
        private const val DECAY_HALF_LIFE_MS = 30L * 24 * 60 * 60 * 1000
        private const val SAVE_DEBOUNCE_MS = 500L
        private const val MAX_LEARNING_WEIGHT = 3
        private const val RECENCY_10_MIN_MS = 10L * 60 * 1000
        private const val RECENCY_1_HOUR_MS = 60L * 60 * 1000
        private const val RECENCY_1_DAY_MS = 24L * 60 * 60 * 1000
        private val LOADER_EXECUTOR = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "user-lexicon-load").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY + 1
            }
        }

        private fun escapeJson(s: String): String {
            val sb = StringBuilder(s.length + 8)
            for (ch in s) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u%04x".format(ch.code))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            return sb.toString()
        }
    }

    /**
     * Minimal zero-dependency RFC 8259 JSON parser so unit tests run identically on JVM & Android.
     */
    private class SimpleJsonParser(private val text: String) {
        private var pos = 0

        fun parseObject(): Map<String, Any?> {
            skipWhitespace()
            val v = parseValue()
            @Suppress("UNCHECKED_CAST")
            return v as? Map<String, Any?> ?: throw IllegalArgumentException("Expected JSON object")
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= text.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (text[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't' -> { expect("true"); true }
                'f' -> { expect("false"); false }
                'n' -> { expect("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '${text[pos]}' at $pos")
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == '}') {
                pos++
                return map
            }
            while (pos < text.length) {
                skipWhitespace()
                val key = parseStr()
                skipWhitespace()
                if (pos >= text.length || text[pos] != ':') {
                    throw IllegalArgumentException("Expected ':' at $pos")
                }
                pos++
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == '}') {
                    pos++
                    return map
                }
                throw IllegalArgumentException("Expected ',' or '}' at $pos")
            }
            throw IllegalArgumentException("Unterminated JSON object")
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < text.length && text[pos] == ']') {
                pos++
                return list
            }
            while (pos < text.length) {
                list.add(parseValue())
                skipWhitespace()
                if (pos < text.length && text[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < text.length && text[pos] == ']') {
                    pos++
                    return list
                }
                throw IllegalArgumentException("Expected ',' or ']' at $pos")
            }
            throw IllegalArgumentException("Unterminated JSON array")
        }

        private fun parseStr(): String {
            if (pos >= text.length || text[pos] != '"') {
                throw IllegalArgumentException("Expected '\"' at $pos")
            }
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val ch = text[pos++]
                if (ch == '"') return sb.toString()
                if (ch == '\\') {
                    if (pos >= text.length) throw IllegalArgumentException("Unterminated escape")
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 > text.length) throw IllegalArgumentException("Invalid \\u escape")
                            val hex = text.substring(pos, pos + 4)
                            sb.append(hex.toInt(16).toChar())
                            pos += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (text[pos] == '-') pos++
            while (pos < text.length && text[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < text.length && text[pos] == '.') {
                isFloat = true
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            val numStr = text.substring(start, pos)
            return if (isFloat) numStr.toDouble() else numStr.toLong()
        }

        private fun expect(literal: String) {
            if (!text.startsWith(literal, pos)) {
                throw IllegalArgumentException("Expected '$literal' at $pos")
            }
            pos += literal.length
        }

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] <= ' ') pos++
        }
    }
}
