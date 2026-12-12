package com.privateassistant.core.assistant

import com.privateassistant.core.DocumentId
import com.privateassistant.core.EvidenceValidator
import com.privateassistant.core.PageText
import com.privateassistant.core.RevisionId
import com.privateassistant.core.RevisionRef
import com.privateassistant.core.RevisionText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrintedLineLookupTest {
    private fun source(id: String, text: String, complete: Boolean = true) = DocumentRetrievalSource(
        RevisionText(RevisionRef(DocumentId(id), RevisionId("r-1")), listOf(PageText(2, text))), complete)

    @Test fun keepsExactUnicodeValueAndOriginalOffsets() {
        val line = "  NET  SALARY : ₹ ०१२,३४५.००"
        val doc = source("first", "🧾\r\n$line\r\nTax: 99")
        val match = requireNotNull(PrintedLineLookup.find("What’s my net salary?", listOf(doc)))
        assertEquals(line, match.lines.single().quote)
        assertEquals(2, match.lines.single().pageNumber)
        assertTrue(EvidenceValidator().validate(match.lines.single(), doc.source).isValid)
    }

    @Test fun matchesArbitraryFullLabelsWithoutSubstringsOrGuessedValues() {
        val doc = source("second", "Next renewal date: May 7\nRenewal date - 04/05/2026\nSalary:\n2500")
        assertEquals("Renewal date - 04/05/2026",
            PrintedLineLookup.find("When is the renewal date?", listOf(doc))?.lines?.single()?.quote)
        for (query in listOf("date", "salary", "Explain my renewal date", "Summarise it", "renewal .*")) {
            assertNull(PrintedLineLookup.find(query, listOf(doc)))
        }
    }

    @Test fun keepsConflictsAndReportsPartialCoverage() {
        val docs = listOf(source("first", "Employer: A"), source("second", "Employer: B", complete = false))
        val result = requireNotNull(PrintedLineLookup.find("Who is my employer?", docs))
        assertTrue(result.partial)
        assertEquals(listOf("Employer: A", "Employer: B"), result.lines.map { it.quote })
        assertEquals(docs.map { it.source.ref }, result.lines.map { it.ref })
    }

    @Test fun limitsMatchesAndNeverQuotesTruncatedNumbers() {
        val many = source("many", (1..9).joinToString("\n") { "Reward: $it" })
        val matches = requireNotNull(PrintedLineLookup.find("my reward", listOf(many)))
        assertTrue(matches.partial)
        assertEquals(6, matches.lines.size)
        val padded = "a".repeat(DocumentPassageRetriever.MAX_TOTAL_UTF16 - 12) + "\nReward: 9999999999"
        assertNull(PrintedLineLookup.find("Reward", listOf(source("long", padded))))
    }
}
