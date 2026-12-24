package com.javaee.aiservice.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ChineseTextTokenizerTest {

    @Test
    void createsChineseBigramsAndKeepsLowercaseAlphanumericWords() {
        assertThat(ChineseTextTokenizer.tokenize("RAG 知识库 v2"))
                .containsExactly("rag", "知识", "识库", "v2");
    }

    @Test
    void createsOverlappingChineseBigramsWithoutRequiringSpaces() {
        List<String> queryTerms = ChineseTextTokenizer.tokenize("年假有多少天");
        List<String> documentTerms = ChineseTextTokenizer.tokenize("员工入职满一年可享受5天年假");

        assertThat(queryTerms).containsExactly("年假", "假有", "有多", "多少", "少天");
        assertThat(documentTerms).contains("年假");
        assertThat(queryTerms).containsAnyElementsOf(documentTerms);
    }

    @Test
    void handlesSingleCharactersBlankAndPunctuation() {
        assertThat(ChineseTextTokenizer.tokenize("假")).containsExactly("假");
        assertThat(ChineseTextTokenizer.tokenize("  ，。！ ")).isEmpty();
        assertThat(ChineseTextTokenizer.tokenize(null)).isEmpty();
    }
}
