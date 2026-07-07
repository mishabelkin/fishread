package org.read.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderDocumentLoaderPdfSelectionTest {

    @Test
    fun scorePdfExtractionForSelection_penalizesBrokenJoinsNotHyphenatedVocabulary() {
        fun contentWith(paragraph: String) = FormattedReaderContent(
            displayTitle = "Paper",
            metadataBlocks = emptyList(),
            contentBlocks = listOf(
                ReaderBlock(ReaderBlockType.Paragraph, paragraph),
                ReaderBlock(
                    ReaderBlockType.Paragraph,
                    "A second paragraph keeps the two candidates identical apart from the joins."
                )
            ),
            footnoteBlocks = emptyList()
        )

        val vocabulary = contentWith(
            "The pre-trained multi-agent system produced non-trivial results in a re-evaluation of the benchmark."
        )
        val brokenJoins = contentWith(
            "The pre- trained multi- agent system produced non- trivial results in a re- evaluation of the benchmark."
        )

        assertTrue(
            scorePdfExtractionForSelection(vocabulary) > scorePdfExtractionForSelection(brokenJoins)
        )
    }

    @Test
    fun pdfExtractionLooksSolid_acceptsRealBodiesRejectsThinOrBrokenOnes() {
        val paragraphs = (1..8).map { index ->
            ReaderBlock(
                ReaderBlockType.Paragraph,
                "Paragraph $index of the extraction contains enough well-formed prose to demonstrate that the primary engine handled this document correctly and completely, " +
                    "with full sentences, ordinary punctuation, and no broken joins anywhere in the reconstructed body text."
            )
        }
        val solid = FormattedReaderContent(
            displayTitle = "Paper",
            metadataBlocks = emptyList(),
            contentBlocks = paragraphs,
            footnoteBlocks = emptyList()
        )
        val thin = solid.copy(contentBlocks = paragraphs.take(2))
        val broken = solid.copy(
            contentBlocks = paragraphs.map {
                it.copy(text = it.text + " The join broke into frag- mented out- put every- where con- stantly.")
            }
        )

        assertTrue(pdfExtractionLooksSolidForSelection(solid))
        assertFalse(pdfExtractionLooksSolidForSelection(thin))
        assertFalse(pdfExtractionLooksSolidForSelection(broken))
    }

    @Test
    fun scorePdfExtractionForSelection_prefers_author_and_abstract_metadata_over_noisy_body_leaks() {
        val clean = FormattedReaderContent(
            displayTitle = "MATHEMATICAL METHODS AND HUMAN THOUGHT IN THE AGE OF AI",
            metadataBlocks = listOf(
                ReaderBlock(ReaderBlockType.Metadata, "MATHEMATICAL METHODS AND HUMAN THOUGHT IN THE AGE OF AI"),
                ReaderBlock(ReaderBlockType.Metadata, "TANYA KLOWDEN AND TERENCE TAO"),
                ReaderBlock(ReaderBlockType.Metadata, "Abstract"),
                ReaderBlock(
                    ReaderBlockType.Metadata,
                    "Artificial intelligence (AI) is the name popularly given to a broad spectrum of computer tools designed to perform increasingly complex cognitive tasks."
                )
            ),
            contentBlocks = listOf(
                ReaderBlock(ReaderBlockType.Heading, "1. Introduction"),
                ReaderBlock(
                    ReaderBlockType.Paragraph,
                    "This is the real opening paragraph of the paper body and should remain in the reader text."
                ),
                ReaderBlock(
                    ReaderBlockType.Paragraph,
                    "This follow-on paragraph should stay in the paper body without the arXiv banner being read aloud."
                )
            ),
            footnoteBlocks = emptyList()
        )

        val noisy = FormattedReaderContent(
            displayTitle = "MATHEMATICAL METHODS AND HUMAN THOUGHT IN THE AGE OF AI",
            metadataBlocks = emptyList(),
            contentBlocks = listOf(
                ReaderBlock(ReaderBlockType.Heading, "MATHEMATICAL METHODS AND HUMAN THOUGHT IN THE AGE OF AI"),
                ReaderBlock(ReaderBlockType.Heading, "TANYA KLOWDEN AND TERENCE TAO"),
                ReaderBlock(ReaderBlockType.Paragraph, "Abstract. Artificial intelligence (AI) is the name popularly given to a broad spectrum of computer tools designed to perform increasingly complex cognitive tasks."),
                ReaderBlock(ReaderBlockType.Paragraph, "arXiv:2603.26524v1 [math.HO] 27 Mar 2026"),
                ReaderBlock(ReaderBlockType.Paragraph, "2 TANYA KLOWDEN AND TERENCE TAO"),
                ReaderBlock(ReaderBlockType.Heading, "1. Introduction"),
                ReaderBlock(
                    ReaderBlockType.Paragraph,
                    "This is the real opening paragraph of the paper body and should remain in the reader text."
                )
            ),
            footnoteBlocks = emptyList()
        )

        assertTrue(
            scorePdfExtractionForSelection(clean) > scorePdfExtractionForSelection(noisy)
        )
    }
}
