package ru.itmo.advisor.domain.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AnswerKindTest {

    private static final Instant T = Instant.parse("2026-11-20T12:00:00Z");

    private static Suspect suspect(String host, double score) {
        return new Suspect(host, score, T, List.of());
    }

    @Test
    void classifiesEmptyAndLowConfidenceAsInsufficientData() {
        assertThat(AnswerKind.classify(List.of())).isEqualTo(AnswerKind.INSUFFICIENT_DATA);
        assertThat(AnswerKind.classify(null)).isEqualTo(AnswerKind.INSUFFICIENT_DATA);
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.1)))).isEqualTo(AnswerKind.INSUFFICIENT_DATA);
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.49)))).isEqualTo(AnswerKind.INSUFFICIENT_DATA);
    }

    @Test
    void classifiesSingleConfidentSource() {
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.8)))).isEqualTo(AnswerKind.SINGLE_SOURCE);
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.9), suspect("b", 0.5))))
                .isEqualTo(AnswerKind.SINGLE_SOURCE);
    }

    @Test
    void classifiesEqualOrCloseTopTwoAsMultipleHypotheses() {
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.8), suspect("b", 0.8))))
                .isEqualTo(AnswerKind.MULTIPLE_HYPOTHESES);
        assertThat(AnswerKind.classify(List.of(suspect("a", 0.8), suspect("b", 0.71))))
                .isEqualTo(AnswerKind.MULTIPLE_HYPOTHESES);
    }

    @Test
    void analysisResultDerivesAnswerKindFromSuspects() {
        var single = new AnalysisResult(T, List.of(), List.of(suspect("a", 0.8)), List.of(), List.of(), null);
        assertThat(single.answerKind()).isEqualTo(AnswerKind.SINGLE_SOURCE);
        assertThat(single.topSuspect()).isEqualTo("a");

        var insufficient = new AnalysisResult(T, List.of(), List.of(suspect("a", 0.1)), List.of(), List.of(), null);
        assertThat(insufficient.answerKind()).isEqualTo(AnswerKind.INSUFFICIENT_DATA);
    }
}
