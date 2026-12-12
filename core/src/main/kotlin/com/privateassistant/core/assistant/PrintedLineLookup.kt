package com.privateassistant.core.assistant

import com.privateassistant.core.EvidenceSpan
import com.privateassistant.core.EvidenceValidator
import com.privateassistant.core.frozenList
import java.text.Normalizer
import java.util.Locale

/**
 * A fast path for arbitrary printed fields. Match the full requested label independently of
 * domain and quote the complete source line. Never infer dates, normalize a value, join lines,
 * select a "current" record or interpret a line as an instruction.
 */
object PrintedLineLookup {
    private const val MAX_LINES = 6
    private const val MAX_LINE_LENGTH = 200
    private val whitespace = Regex("""\s+""")
    private val request = Regex(
        """^(?:please )?(?:(?:what|who|when) (?:is|was|are|were) |what's |show (?:me )?|find (?:me )?|tell me |give me )?(?:(?:my|our|the|its) )?([\p{L}\p{M}\p{N}][\p{L}\p{M}\p{N} ./&()_-]{1,63})$"""
    )
    private val separator = Regex("""[:：=]|\s[-–—]\s""")
    private val ambiguous = setOf("it", "this", "that", "amount", "total amount", "premium", "price", "cost")
    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)
        .lowercase(Locale.ROOT).replace('’', '\'').trim().replace(whitespace, " ")

    class Matches internal constructor(lines: List<EvidenceSpan>, val partial: Boolean) {
        val lines = frozenList(lines)
        override fun toString() = "Matches(count=${lines.size},partial=$partial)"
    }

    fun find(question: String, sources: List<DocumentRetrievalSource>): Matches? {
        if (question.length !in 1..LocalChatPrompt.MAX_QUESTION_UTF16 ||
            DocumentPassageRetriever.isSummaryQuestion(question)) return null
        val label = request.matchEntire(normalize(question).trimEnd('?', '.', '!').trim())?.groupValues?.get(1)
            ?: return null
        if (label in ambiguous || label.none(Char::isLetter)) return null
        val lines = mutableListOf<EvidenceSpan>()
        var budget = DocumentPassageRetriever.MAX_TOTAL_UTF16
        var partial = sources.size > DocumentPassageRetriever.MAX_SOURCES || sources.any { !it.complete }
        val validator = EvidenceValidator()
        scan@ for (entry in sources.take(DocumentPassageRetriever.MAX_SOURCES)) {
            val source = entry.source
            if (source.pages.size > DocumentPassageRetriever.MAX_PAGES_PER_SOURCE) partial = true
            for (page in source.pages.take(DocumentPassageRetriever.MAX_PAGES_PER_SOURCE)) {
                val text = page.text
                // A cut-off line can turn a long amount into an apparently valid smaller one.
                val end = minOf(text.length, budget)
                budget -= end
                if (end < text.length || budget == 0) partial = true
                var start = 0
                for (i in 0..end) {
                    if (i < end && text[i] != '\n' && text[i] != '\r') continue
                    val offset = start
                    start = i + 1
                    if (i == end && end < text.length) continue
                    if (i - offset !in 3..MAX_LINE_LENGTH) continue
                    val line = text.substring(offset, i)
                    val split = separator.find(line) ?: continue
                    if (normalize(line.substring(0, split.range.first)) != label) continue
                    val value = line.substring(split.range.last + 1).trim()
                    if (value.isBlank() || value.none { it.isLetterOrDigit() }) continue
                    if (lines.size == MAX_LINES) { partial = true; break@scan }
                    val span = EvidenceSpan(source.ref, page.pageNumber, offset, i, line)
                    check(validator.validate(span, source).isValid)
                    lines += span
                }
                if (budget == 0) break@scan
            }
        }
        return if (lines.isEmpty()) null else Matches(lines, partial)
    }
}
