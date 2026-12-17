package dev.jarvis.terminal.voice

/**
 * Splits a streaming answer into speakable sentences as the tokens arrive.
 *
 * The point is latency, not linguistics: the first sentence can be synthesised and played
 * while the model is still writing the second one. Deliberately conservative — a full stop
 * only ends a sentence when whitespace follows, so "3.5" and "e.g." do not fragment, and a
 * long run without punctuation is cut anyway rather than keeping the voice silent.
 */
class SentenceSplitter(private val maxLen: Int = 220) {
    private val buffer = StringBuilder()

    fun feed(piece: String): List<String> {
        if (piece.isEmpty()) return emptyList()
        buffer.append(piece)
        val out = mutableListOf<String>()
        while (true) {
            val cut = boundary(buffer)
            if (cut <= 0) break
            val sentence = buffer.substring(0, cut).trim()
            buffer.delete(0, cut)
            if (sentence.isNotEmpty()) out.add(sentence)
        }
        if (buffer.length > maxLen) {
            val sentence = buffer.toString().trim()
            buffer.setLength(0)
            if (sentence.isNotEmpty()) out.add(sentence)
        }
        return out
    }

    fun flush(): String {
        val rest = buffer.toString().trim()
        buffer.setLength(0)
        return rest
    }

    // Index just past the terminator, or -1 when no sentence is complete yet.
    private fun boundary(text: CharSequence): Int {
        for (i in text.indices) {
            val c = text[i]
            if (c != '.' && c != '!' && c != '?' && c != '\n') continue
            if (i < 2) continue                       // ".5" or a lone "?"
            val next = text.getOrNull(i + 1) ?: ' '   // end of stream counts as a break
            if (next != ' ' && next != '\n' && next != '\t') continue
            // A trailing run of quotes/brackets belongs with the sentence.
            var end = i + 1
            while (end < text.length && (text[end] == '"' || text[end] == ')' || text[end] == ']' || text[end] == '”')) end++
            return end
        }
        return -1
    }
}
