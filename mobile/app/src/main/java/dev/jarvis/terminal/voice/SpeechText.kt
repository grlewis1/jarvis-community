package dev.jarvis.terminal.voice

/**
 * Text shaping shared by the phone's own voice and the watch relay.
 *
 * Both paths hand text to the hub's Piper, which does not understand markdown: the model writes
 * "**Disks** - cache pool...", "- disk1: **93%**", and those asterisks come out as a stumble/click.
 * Both paths also need the same sentence-sized requests: a whole 1,200-character answer in one
 * /api/tts call is slow to synthesise and produces a long clip that takes ~16 s to cross the watch's
 * Bluetooth link before anything is heard.
 */
object SpeechText {

    /** Plain prose for the voice engine: no markdown, no bullets, no bare headings. */
    fun speakable(text: String): String {
        return text
            .replace(Regex("\\*\\*|__|\\*|`|~~"), "")
            .replace(Regex("(?m)^\\s*(?:[-*\\u2022\\u2013])\\s+"), "")
            .replace(Regex("(?m)^\\s*#+\\s*"), "")
            .replace("\u2014", ", ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    /** Sentence-ish pieces of at most [maxChars], so each TTS request stays short. */
    fun chunks(text: String, maxChars: Int = 140): List<String> {
        val pieces = text
            .split(Regex("(?<=[.!?;:,])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (pieces.isEmpty()) return listOf(text)

        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (piece in pieces) {
            if (current.isNotEmpty() && current.length + piece.length + 1 > maxChars) {
                chunks.add(current.toString())
                current.clear()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(piece)
        }
        if (current.isNotEmpty()) chunks.add(current.toString())
        return chunks
    }
}
