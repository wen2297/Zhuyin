package com.zhuyin9grid.ime

/**
 * Pure-Kotlin deterministic Taiwan Mandarin homophone disambiguation and modern
 * everyday Taiwan vocabulary overlay (zero native JNI, zero network, O(1) lookup).
 *
 * All transition bonuses are strictly bounded to `[0.8, 1.8]` natural log-probability
 * units so they resolve everyday ties cleanly without overriding strong multi-char
 * phrases, user habits, or manual Node Overrides.
 */
object TaiwanContextScorer {

    // --- 再 vs 在 ---
    private val ZAI_AGAIN_BEFORE = hashSetOf(
        "見", "來", "去", "說", "看", "試", "買", "吃", "問", "給",
        "一次", "等等", "看看", "想想", "決定", "確認", "幫", "改", "傳", "打",
        "講", "聊", "約", "晚點", "一下", "加", "換", "重", "想", "找"
    )
    private val ZAI_AGAIN_AFTER = hashSetOf(
        "不要", "別", "不用", "明天", "下次", "晚點", "等一下", "先", "改天", "後天", "等等"
    )
    private val ZAI_AT_BEFORE = hashSetOf(
        "哪", "哪裡", "家", "這裡", "那裡", "這邊", "那邊", "公司", "學校", "外面",
        "裡面", "上面", "下面", "一起", "看", "做", "想", "吃", "等", "忙",
        "用", "打", "找", "跑", "工作", "上班", "睡覺", "開車", "路上", "車上", "床上", "線上"
    )
    private val ZAI_AT_AFTER = hashSetOf(
        "我", "你", "他", "她", "它", "我們", "你們", "他們", "大家", "現在", "人", "都", "還", "正"
    )

    // --- 得 vs 的 vs 地 ---
    private val DE_COMPLEMENT_AFTER = hashSetOf(
        "覺", "記", "值", "懂", "看", "聽", "寫", "打", "講", "說",
        "吃", "跑", "走", "長", "變", "搞", "弄", "做", "買", "拿",
        "睡", "玩", "唱", "跳", "飛", "坐", "站", "開", "關", "想"
    )
    private val DE_COMPLEMENT_BEFORE = hashSetOf(
        "很", "好", "快", "慢", "多", "少", "對", "錯", "不錯", "清楚",
        "出來", "起來", "下去", "到", "了", "住", "動", "真", "太", "超",
        "超好", "很快", "很慢", "很好", "很棒", "很讚", "不錯"
    )
    private val DE_PARTICLE_BEFORE = hashSetOf(
        "時候", "東西", "地方", "人", "事", "話", "感覺", "意思", "問題",
        "方式", "效果", "結果", "手機", "鍵盤", "時間", "世界", "生活", "心情"
    )
    private val DI_ADVERB_AFTER = hashSetOf(
        "慢慢", "好好", "快快", "靜靜", "輕輕", "直接", "自動", "順順", "清楚", "認真", "仔細"
    )

    // --- 做 vs 作 ---
    private val ZUO_DO_WORDS = hashSetOf(
        "做事", "做什麼", "做好", "做完", "做飯", "做菜", "做夢", "做決定", "做不到", "做不完"
    )
    private val ZUO_FORMAL_WORDS = hashSetOf(
        "作業", "工作", "操作", "動作", "作品", "合作", "製作", "作者", "作用", "發作"
    )

    // --- 已 vs 以 ---
    private val YI_ALREADY_WORDS = hashSetOf("已經", "而已", "早已")
    private val YI_BY_WORDS = hashSetOf("以前", "以後", "以為", "可以", "所以", "以及", "以上", "以下", "以外", "以免")

    private const val STRONG_CONTEXT_BONUS = 1.6
    private const val MEDIUM_CONTEXT_BONUS = 1.15
    private const val MILD_CONTEXT_BONUS = 0.85

    /**
     * Returns a bounded log-prob transition bonus (`0.0` or in `[0.85, 1.6]`) for
     * `currWord` given `prevWord` (left neighbor or preceding DAG segment) and
     * optional `nextWord` (following DAG segment, if known).
     */
    fun transitionBonus(
        prevWord: String?,
        currWord: String,
        nextWord: String? = null
    ): Double {
        if (currWord.isEmpty()) return 0.0
        var bonus = 0.0

        // Multi-character everyday target words (做/作, 已/以)
        when (currWord) {
            in ZUO_DO_WORDS -> bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
            in ZUO_FORMAL_WORDS -> bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
            in YI_ALREADY_WORDS -> bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
            in YI_BY_WORDS -> bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
        }

        // Single-char or leading-char homophone checks
        val head = currWord.substring(0, 1)
        val tail = if (currWord.length >= 2) currWord.substring(1) else nextWord

        when (head) {
            "再" -> {
                if (prevWord != null && prevWord in ZAI_AGAIN_AFTER) {
                    bonus = maxOf(bonus, STRONG_CONTEXT_BONUS)
                }
                if (tail != null && (tail in ZAI_AGAIN_BEFORE || (tail.isNotEmpty() && tail.substring(0, 1) in ZAI_AGAIN_BEFORE))) {
                    bonus = maxOf(bonus, STRONG_CONTEXT_BONUS)
                }
            }
            "在" -> {
                if (prevWord != null && prevWord in ZAI_AT_AFTER) {
                    bonus = maxOf(bonus, MILD_CONTEXT_BONUS)
                }
                if (tail != null && (tail in ZAI_AT_BEFORE || (tail.isNotEmpty() && tail.substring(0, 1) in ZAI_AT_BEFORE))) {
                    bonus = maxOf(bonus, STRONG_CONTEXT_BONUS)
                }
            }
            "得" -> {
                val afterVerb = prevWord != null &&
                    (prevWord in DE_COMPLEMENT_AFTER || prevWord.takeLast(1) in DE_COMPLEMENT_AFTER)
                val beforeComp = tail != null &&
                    (tail in DE_COMPLEMENT_BEFORE || (tail.isNotEmpty() && tail.substring(0, 1) in DE_COMPLEMENT_BEFORE))
                if (afterVerb && beforeComp) {
                    bonus = maxOf(bonus, STRONG_CONTEXT_BONUS)
                } else if (afterVerb) {
                    bonus = maxOf(bonus, MILD_CONTEXT_BONUS)
                } else if (beforeComp && currWord.length >= 2) {
                    // Phrase like "得很快" / "得不錯" / "得清楚"
                    bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
                }
            }
            "的" -> {
                if (tail != null && tail in DE_PARTICLE_BEFORE) {
                    bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
                }
            }
            "地" -> {
                if (prevWord != null && prevWord in DI_ADVERB_AFTER) {
                    bonus = maxOf(bonus, MEDIUM_CONTEXT_BONUS)
                }
            }
        }

        return bonus.coerceIn(0.0, 1.8)
    }

    /**
     * Evaluates internal context transitions across a decoded sentence's segments
     * plus the optional left context anchor [prevContextWord].
     */
    fun sentenceBonus(prevContextWord: String?, segments: List<DictEntry>): Double {
        if (segments.isEmpty()) return 0.0
        var total = 0.0
        for (i in segments.indices) {
            val prev = if (i == 0) prevContextWord else segments[i - 1].word
            val next = if (i + 1 < segments.size) segments[i + 1].word else null
            total += transitionBonus(prev, segments[i].word, next)
        }
        return total
    }
}

/**
 * High-frequency modern Taiwan everyday words that older `libchewing` snapshots
 * sometimes miss or under-rank, calibrated on the EXACT unified log-probability
 * scale (moderate everyday phrase frequencies, never inflated above core top words).
 */
object ModernTaiwanLexicon {
    private val PHRASE_MIN_FREQ: Map<String, Int> = mapOf(
        "目前" to 92_000,
        "預判" to 42_000,
        "這樣" to 95_000,
        "怎麼會這樣" to 48_000,
        "不知道" to 110_000,
        "不好意思" to 110_000,
        "沒關係" to 105_000,
        "為什麼" to 105_000,
        "什麼時候" to 85_000,
        "防誤觸" to 38_000,
        "熱區" to 36_000,
        "輸入法" to 68_000,
        "九宮格" to 58_000,
        "注音" to 62_000,
        "貼圖" to 52_000,
        "表情符號" to 46_000,
        "閃退" to 42_000,
        "截圖" to 55_000,
        "更新" to 78_000,
        "設定" to 82_000,
        "超商" to 62_000,
        "外送" to 58_000,
        "蝦皮" to 56_000,
        "好市多" to 52_000,
        "載具" to 48_000,
        "悠遊卡" to 52_000,
        "高鐵" to 68_000,
        "捷運" to 72_000,
        "掛號" to 54_000,
        "外帶" to 56_000,
        "內用" to 52_000,
        "轉帳" to 58_000,
        "刷卡" to 58_000,
        "晚點再說" to 54_000,
        "先這樣" to 64_000,
        "差不多" to 85_000,
        "應該可以" to 68_000,
        "再見" to 88_000,
        "再說" to 78_000,
        "在家" to 92_000,
        "在哪裡" to 88_000,
        "在哪" to 84_000,
        "得很快" to 46_000,
        "得很好" to 52_000,
        "得不錯" to 48_000,
        "真的假的" to 72_000,
        "可以喔" to 48_000,
        "對啊" to 68_000,
        "沒問題" to 92_000,
        "稍等一下" to 62_000,
        "太誇張" to 56_000,
        "怎麼辦" to 84_000,
        "差不多了" to 56_000,
        "已經" to 110_000,
        "而已" to 78_000,
        "以前" to 95_000,
        "以後" to 92_000,
        "以為" to 88_000,
        "做事" to 64_000,
        "做什麼" to 72_000,
        "做好" to 68_000,
        "做完" to 64_000,
        "作業" to 74_000,
        "工作" to 110_000,
        "操作" to 72_000,
        "動作" to 72_000,
        "合作" to 74_000,
        "製作" to 68_000,
        "吃飽了" to 62_000,
        "回家了" to 62_000,
        "上班" to 82_000,
        "下班" to 82_000,
        "睡覺" to 76_000,
        "開車" to 72_000,
        "手機" to 95_000,
        "鍵盤" to 64_000,
        "電腦" to 92_000,
        "充電" to 58_000,
        "網路" to 84_000,
        "wifi" to 0,
        "訊息" to 74_000,
        "電話" to 86_000,
        "地址" to 64_000,
        "時間" to 108_000,
        "明天" to 96_000,
        "今天" to 112_000,
        "昨天" to 92_000,
        "後天" to 64_000,
        "改天" to 64_000,
        "下次" to 72_000,
        "晚點" to 74_000,
        "公園" to 78_000,
        "外面" to 84_000,
        "裡面" to 82_000,
        "早餐" to 78_000,
        "午餐" to 78_000,
        "晚餐" to 80_000,
        "宵夜" to 58_000,
        "咖啡" to 82_000,
        "奶茶" to 64_000,
        "珍奶" to 56_000,
        "火鍋" to 68_000,
        "拉麵" to 62_000,
        "便當" to 68_000,
        "公車" to 76_000,
        "機車" to 76_000,
        "會議" to 74_000,
        "遊戲" to 80_000,
        "煮飯" to 62_000,
        "溫室" to 46_000,
        "散步" to 64_000,
        "運動" to 82_000,
        "下雨" to 76_000,
        "天氣" to 88_000,
        "期中考" to 58_000,
        "沒辦法" to 78_000,
        "看一下" to 72_000,
        "明天見" to 68_000,
        "真的" to 105_000,
        "覺得" to 102_000,
        "應該" to 102_000,
        "記得" to 84_000,
        "可以" to 110_000,
        "什麼" to 108_000,
        "家裡" to 86_000,
        "公司" to 96_000,
        "學校" to 92_000,
        "餐廳" to 78_000,
        "電影" to 84_000,
        "朋友" to 98_000,
        "大家" to 98_000,
        "取貨" to 56_000,
        "買菜" to 58_000,
        "咖啡廳" to 56_000,
        "健身房" to 56_000,
        "順暢" to 64_000,
        "順暢度" to 52_000,
        "等一下" to 86_000,
        "不要" to 104_000,
        "不用" to 88_000,
        "當然" to 88_000,
        "可能" to 106_000,
        "應該" to 102_000,
        "覺得" to 108_000,
        "記得" to 88_000,
        "值得" to 74_000,
        "確定" to 84_000,
        "確認" to 78_000,
        "決定" to 88_000,
        "謝謝" to 108_000,
        "拜託" to 72_000,
        "加油" to 72_000,
        "辛苦了" to 72_000,
        "晚安" to 72_000,
        "早安" to 72_000,
        "午安" to 52_000,
        "恭喜" to 68_000,
        "不好吃" to 56_000,
        "很好吃" to 68_000,
        "超讚" to 48_000,
        "好用" to 62_000,
        "划算" to 52_000,
        "方便" to 86_000,
        "麻煩" to 84_000,
        "清楚" to 82_000,
        "習慣" to 82_000,
        "天氣" to 84_000,
        "公園" to 78_000,
        "期中考" to 56_000,
        "餐廳" to 74_000
    )

    fun boostFreq(word: String, rawFreq: Int): Int {
        val floor = PHRASE_MIN_FREQ[word] ?: return rawFreq
        return if (rawFreq in 1 until floor) floor else rawFreq
    }
}
