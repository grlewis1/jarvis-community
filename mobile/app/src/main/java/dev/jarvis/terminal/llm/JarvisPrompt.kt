package dev.jarvis.terminal.llm

/**
 * Turns model output into text that a speech synthesiser can read without tripping over
 * markdown or punctuation it would otherwise vocalise. The hub owns the assistant's persona
 * and the conversation; this helper only prepares a reply for the phone's fallback speaker.
 */
object JarvisPrompt {

    private val abbreviations = listOf(
        "e.g." to "for example",
        "i.e." to "that is",
        "etc." to "and so on",
        "vs." to "versus",
        "approx." to "approximately",
        "Dr." to "Doctor",
        "Mr." to "Mister",
        "Mrs." to "Missus",
        "St." to "Saint",
    )

    /**
     * Turns model output into something a TTS engine can read without tripping over
     * punctuation it would otherwise vocalise.
     */
    fun forSpeech(raw: String): String {
        var text = raw

        // fenced code blocks and inline code
        text = text.replace(Regex("```[\\s\\S]*?```"), " ")
        text = text.replace(Regex("`([^`]*)`"), "$1")

        // markdown structure
        text = text.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        text = text.replace(Regex("(?m)^\\s*[-*+]\\s+"), "")
        text = text.replace(Regex("(?m)^\\s*\\d+[.)]\\s+"), "")
        text = text.replace(Regex("[*_]{1,3}"), "")

        // links -> label
        text = text.replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")

        abbreviations.forEach { (from, to) -> text = text.replace(from, to) }
        text = text.replace("&", " and ")

        // Clock times first: "10:55" -> "ten fifty five". Left as digits the
        // lexicon tokeniser mangles them into an out-of-vocabulary word and
        // silently drops it from the audio.
        text = text.replace(Regex("\\b(\\d{1,2}):(\\d{2})\\b")) { match ->
            val hour = match.groupValues[1].toIntOrNull()
            val minute = match.groupValues[2].toIntOrNull()
            if (hour == null || minute == null || minute > 59) {
                match.value
            } else {
                val spokenHour = if (hour == 0 || hour == 12) "twelve" else numberToWords(hour.toLong())
                val spokenMinute = when {
                    minute == 0 -> "o'clock"
                    minute < 10 -> "oh " + numberToWords(minute.toLong())
                    else -> numberToWords(minute.toLong())
                }
                "$spokenHour $spokenMinute"
            }
        }

        // Any remaining digit run becomes words, for the same reason.
        text = text.replace(Regex("\\d+")) { match ->
            match.value.toLongOrNull()?.let { numberToWords(it) } ?: match.value
        }

        // strip emoji / pictographs
        text = text.replace(Regex("[\\uD800-\\uDBFF\\uDC00-\\uDFFF\\u2600-\\u27BF]"), "")

        // collapse whitespace
        text = text.replace(Regex("[ \\t]+"), " ")
        text = text.replace(Regex("\\n{2,}"), ". ")
        text = text.replace(Regex("\\n"), " ")
        text = text.replace(Regex("\\.\\s*\\."), ".")

        return text.trim()
    }

    private val smallNumbers = listOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
        "seventeen", "eighteen", "nineteen",
    )

    private val tensWords = listOf(
        "", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety",
    )

    /**
     * Spoken form of a number. Uses spaces rather than hyphens because speech-engine
     * lexicons are keyed on standalone words.
     */
    private fun numberToWords(value: Long): String = when {
        value < 0 -> "minus " + numberToWords(-value)
        value < 20 -> smallNumbers[value.toInt()]
        value < 100 -> {
            val tens = tensWords[(value / 10).toInt()]
            val rest = value % 10
            if (rest == 0L) tens else "$tens ${smallNumbers[rest.toInt()]}"
        }
        value < 1_000 -> {
            val hundreds = smallNumbers[(value / 100).toInt()] + " hundred"
            val rest = value % 100
            if (rest == 0L) hundreds else "$hundreds and ${numberToWords(rest)}"
        }
        value < 1_000_000 -> {
            val thousands = numberToWords(value / 1_000) + " thousand"
            val rest = value % 1_000
            if (rest == 0L) thousands else "$thousands ${numberToWords(rest)}"
        }
        else -> {
            val millions = numberToWords(value / 1_000_000) + " million"
            val rest = value % 1_000_000
            if (rest == 0L) millions else "$millions ${numberToWords(rest)}"
        }
    }
}
