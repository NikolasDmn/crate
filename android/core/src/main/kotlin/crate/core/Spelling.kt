package crate.core

/** Ways of spelling a name other than the way it is written, so that search can meet them. */
object Spelling {
    /**
     * [plain] text holding Greek or Japanese kana, as it would likely be typed on a Latin keyboard.
     * Null when it holds neither. Kanji are left as they are.
     */
    fun latin(plain: String): String? {
        if (plain.none { it in GREEK_LETTERS || it in KANA }) return null
        val out = StringBuilder()
        var doubled = false
        var i = 0
        while (i < plain.length) {
            val c = plain[i]
            if (c in KANA) {
                // Katakana sits a fixed way above hiragana, and reads the same.
                val here = hiragana(c)
                val pair = if (i + 1 < plain.length) SOUNDS["$here${hiragana(plain[i + 1])}"] else null
                when {
                    here == 'っ' -> doubled = true
                    here == 'ー' -> {}
                    else -> {
                        val sound = pair ?: SOUNDS["$here"] ?: "$c"
                        if (doubled) out.append(sound.first())
                        out.append(sound)
                        doubled = false
                        if (pair != null) i++
                    }
                }
            } else {
                val two = if (i + 1 < plain.length) GREEK_PAIRS[plain.substring(i, i + 2)] else null
                if (two != null) {
                    out.append(two)
                    i++
                } else out.append(GREEK[c] ?: "$c")
            }
            i++
        }
        return out.toString()
    }

    /**
     * One spelling for the many ways Greek is typed in Latin letters ("chaos" and "haos", "ei" and "i").
     * Only compared with another such key.
     */
    fun loose(text: String): String = LOOSE.fold(text) { all, (from, to) -> all.replace(from, to) }

    /** True when [word] is one slip away from [other]: a letter wrong, missing, extra or swapped. */
    fun near(word: String, other: String): Boolean {
        if (kotlin.math.abs(word.length - other.length) > 1) return false
        var i = 0
        while (i < word.length && i < other.length && word[i] == other[i]) i++
        val rest = word.substring(i)
        val there = other.substring(i)
        return when {
            rest.length == there.length -> rest.drop(1) == there.drop(1) ||
                rest.length > 1 && rest[0] == there[1] && rest[1] == there[0] && rest.drop(2) == there.drop(2)
            rest.length > there.length -> rest.drop(1) == there
            else -> there.drop(1) == rest
        }
    }

    private fun hiragana(c: Char) = if (c in 'ァ'..'ヶ') c - 0x60 else c

    private val GREEK_LETTERS = 'α'..'ω'
    private val KANA = 'ぁ'..'ー'

    private val GREEK = mapOf(
        'α' to "a", 'β' to "v", 'γ' to "g", 'δ' to "d", 'ε' to "e", 'ζ' to "z", 'η' to "i", 'θ' to "th", 'ι' to "i",
        'κ' to "k", 'λ' to "l", 'μ' to "m", 'ν' to "n", 'ξ' to "x", 'ο' to "o", 'π' to "p", 'ρ' to "r", 'σ' to "s",
        'ς' to "s", 'τ' to "t", 'υ' to "y", 'φ' to "f", 'χ' to "ch", 'ψ' to "ps", 'ω' to "o",
    )
    private val GREEK_PAIRS = mapOf("ου" to "ou", "μπ" to "b", "ντ" to "d", "γκ" to "g", "γγ" to "ng", "αυ" to "av", "ευ" to "ev")

    private val LOOSE = listOf(
        "ch" to "h", "ph" to "f", "ks" to "x", "ei" to "i", "oi" to "i", "ai" to "e", "y" to "i", "w" to "o", "b" to "v", "mp" to "v",
    )

    private val SOUNDS: Map<String, String> = buildMap {
        fun row(kana: String, sounds: String) = kana.toList().zip(sounds.split(' ')).forEach { (k, s) -> put("$k", s) }
        row("あいうえお", "a i u e o")
        row("ぁぃぅぇぉ", "a i u e o")
        row("かきくけこ", "ka ki ku ke ko")
        row("がぎぐげご", "ga gi gu ge go")
        row("さしすせそ", "sa shi su se so")
        row("ざじずぜぞ", "za ji zu ze zo")
        row("たちつてと", "ta chi tsu te to")
        row("だぢづでど", "da ji zu de do")
        row("なにぬねの", "na ni nu ne no")
        row("はひふへほ", "ha hi fu he ho")
        row("ばびぶべぼ", "ba bi bu be bo")
        row("ぱぴぷぺぽ", "pa pi pu pe po")
        row("まみむめも", "ma mi mu me mo")
        row("やゆよ", "ya yu yo")
        row("らりるれろ", "ra ri ru re ro")
        row("わをんゔ", "wa o n vu")
        // A small ya, yu or yo joins the sound before it.
        for ((kana, start) in "きぎにひびぴみり".toList().zip("ky gy ny hy by py my ry".split(' '))) {
            put("${kana}ゃ", "${start}a"); put("${kana}ゅ", "${start}u"); put("${kana}ょ", "${start}o")
        }
        for ((kana, start) in "しじち".toList().zip("sh j ch".split(' '))) {
            put("${kana}ゃ", "${start}a"); put("${kana}ゅ", "${start}u"); put("${kana}ょ", "${start}o")
        }
        // Sounds of words from other languages, such as "party" and "violin".
        for ((kana, start) in "しじちふゔ".toList().zip("sh j ch f v".split(' '))) put("${kana}ぇ", "${start}e")
        for ((kana, start) in "ふゔ".toList().zip("f v".split(' '))) {
            put("${kana}ぁ", "${start}a"); put("${kana}ぃ", "${start}i"); put("${kana}ぉ", "${start}o")
        }
        put("てぃ", "ti"); put("でぃ", "di"); put("うぃ", "wi"); put("うぇ", "we")
    }
}
