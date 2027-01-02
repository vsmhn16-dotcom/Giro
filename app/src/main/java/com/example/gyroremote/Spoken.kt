package com.example.gyroremote

import java.text.Normalizer

/** Готує текст для голосів робота: вони знають лише українські літери, а цифр і скорочень - ні. */
object Spoken {
    /** Знаки, які знає модель голосу; номер знака - його місце в рядку. */
    private const val SIGNS = "_^$ !',-.:;?абвгґдеєжзиіїйклмнопрстуфхцчшщьюя\u0301\u0306\u0308—"

    private val ONES = listOf("нуль", "один", "два", "три", "чотири", "п'ять", "шість", "сім", "вісім", "дев'ять")
    private val TEENS = listOf("десять", "одинадцять", "дванадцять", "тринадцять", "чотирнадцять", "п'ятнадцять", "шістнадцять", "сімнадцять", "вісімнадцять", "дев'ятнадцять")
    private val TENS = listOf("", "", "двадцять", "тридцять", "сорок", "п'ятдесят", "шістдесят", "сімдесят", "вісімдесят", "дев'яносто")
    private val HUNDREDS = listOf("", "сто", "двісті", "триста", "чотириста", "п'ятсот", "шістсот", "сімсот", "вісімсот", "дев'ятсот")
    private val DATES = listOf(
        "", "перше", "друге", "третє", "четверте", "п'яте", "шосте", "сьоме", "восьме", "дев'яте", "десяте", "одинадцяте", "дванадцяте", "тринадцяте",
        "чотирнадцяте", "п'ятнадцяте", "шістнадцяте", "сімнадцяте", "вісімнадцяте", "дев'ятнадцяте", "двадцяте"
    )
    private val MONTHS = listOf("січня", "лютого", "березня", "квітня", "травня", "червня", "липня", "серпня", "вересня", "жовтня", "листопада", "грудня")

    /** З якими словами «одна», «дві». */
    private val SHE = listOf("годин", "хвилин", "секунд", "точ", "мітк", "літер", "деталь", "деталі", "помилк", "команд", "тисяч", "кімнат", "ліні")
    private val LATIN = mapOf(
        "a" to "а", "b" to "б", "c" to "к", "d" to "д", "e" to "е", "f" to "ф", "g" to "г", "h" to "х", "i" to "і", "j" to "дж", "k" to "к", "l" to "л", "m" to "м",
        "n" to "н", "o" to "о", "p" to "п", "q" to "к", "r" to "р", "s" to "с", "t" to "т", "u" to "у", "v" to "в", "w" to "в", "x" to "кс", "y" to "й", "z" to "з"
    )
    private val SHORT = listOf(
        "км/год" to "кілометрів на годину", "°" to " градусів", "%" to " відсотків", "м²" to " квадратних метрів", "№" to "номер ", "+" to " плюс ", "=" to " дорівнює ", "&" to " і "
    )

    fun number(n: Int, she: Boolean = false): String {
        if (n < 0) return "мінус " + number(-n, she)
        if (n == 0) return ONES[0]
        val out = ArrayList<String>()
        fun small(k: Int, she: Boolean) {
            if (k >= 100) out += HUNDREDS[k / 100]
            val t = k % 100
            if (t in 10..19) out += TEENS[t - 10] else {
                if (t >= 20) out += TENS[t / 10]
                if (t % 10 > 0) out += if (she && t % 10 == 1) "одна" else if (she && t % 10 == 2) "дві" else ONES[t % 10]
            }
        }
        fun group(k: Int, she: Boolean, one: String, few: String, many: String) {
            if (k == 0) return
            small(k, she)
            out += if (k % 100 in 11..14) many else if (k % 10 == 1) one else if (k % 10 in 2..4) few else many
        }
        group(n / 1_000_000 % 1000, false, "мільйон", "мільйони", "мільйонів")
        group(n / 1000 % 1000, true, "тисяча", "тисячі", "тисяч")
        small(n % 1000, she)
        return out.joinToString(" ")
    }

    /** Текст словами: «21 година» -> «двадцять одна година». */
    fun words(text: String): String {
        var s = text.lowercase()
        for ((a, b) in SHORT) s = s.replace(a, b)
        s = s.replace(Regex("[’ʼ`‘]"), "'").replace(Regex("[«»\"()\\[\\]]"), " ").replace(Regex("[–]"), "—").replace("\n", ". ").replace("…", ".")
        // дробові: 3.5 -> три і п'ять
        s = s.replace(Regex("(\\d+)[.,](\\d+)")) { "${it.groupValues[1]} і ${it.groupValues[2]}" }
        s = s.replace(Regex("(\\d{1,9})(\\s*)([а-яіїєґ']*)")) { m ->
            val n = m.groupValues[1].toInt()
            val next = m.groupValues[3]
            val said = if (next in MONTHS && n in 1..31) (if (n <= 20) DATES[n] else if (n == 30) "тридцяте" else TENS[n / 10] + " " + DATES[n % 10])
            else number(n, SHE.any { next.startsWith(it) })
            if (next.isEmpty()) said + m.groupValues[2] else "$said $next"
        }
        s = s.map { c -> LATIN[c.toString()] ?: c.toString() }.joinToString("")
        return s.replace(Regex("[^а-яіїєґ' !,.:;?—-]"), " ").replace(Regex("\\s+"), " ").trim()
    }

    /** Речення окремо: перше лунає відразу, поки рахуються наступні. */
    fun sentences(text: String): List<String> {
        val out = ArrayList<String>()
        for (p in words(text).split(Regex("(?<=[.!?])\\s+"))) {
            if (p.none { it.isLetter() }) continue
            if (out.isNotEmpty() && out.last().length < 12) out[out.size - 1] = out.last() + " " + p else out += p
        }
        return out
    }

    /**
     * Розмір звукового буфера в байтах: пів секунди, але не менше, ніж просить телефон. Обов'язково
     * парний: один відлік - два байти, непарний буфер Android не приймає.
     */
    fun buffer(least: Int, rate: Int): Int = (maxOf(least, rate) + 1) / 2 * 2

    /** Номери знаків для моделі: між кожними двома - порожній. */
    fun signs(sentence: String): LongArray {
        val out = ArrayList<Long>()
        out += 1
        out += 0
        for (c in Normalizer.normalize(sentence, Normalizer.Form.NFD)) {
            val k = SIGNS.indexOf(c)
            if (k < 3) continue
            out += k.toLong()
            out += 0
        }
        out += 2
        return out.toLongArray()
    }
}
