package dev.jarvis.terminal

/**
 * The hub writes for a screen and a voice at once, so its answers arrive with markdown in them.
 * Neither the transcript nor the speaker wants `**bold**` read out, so it is flattened once, at
 * the point where the answer becomes something a person reads or hears.
 */
object Markdown {
    private val bold = Regex("\\*\\*([^*]+)\\*\\*")
    private val italic = Regex("(?<=^|\\s)[*_]([^*_]+)[*_](?=\\s|$)")
    private val code = Regex("`([^`]*)`")
    private val bullets = Regex("^\\s*[-*+]\\s+", RegexOption.MULTILINE)
    private val headings = Regex("^#{1,6}\\s*", RegexOption.MULTILINE)
    private val citation = Regex("\\[[0-9]+\\]")
    private val links = Regex("\\[([^\\]]*)\\]\\([^)]*\\)")

    fun plain(text: String): String = text
        .replace(links, "$1")
        .replace(bold, "$1")
        .replace(code, "$1")
        .replace(italic, "$1")
        .replace(citation, "")
        .replace(headings, "")
        .replace(bullets, "")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}
