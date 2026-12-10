package ru.itmo.advisor.domain.model;

import java.time.Instant;
import java.util.List;

/** Итог разбора инцидента. Сохраняется целиком и отдаётся интерфейсу. */
public record AnalysisResult(
        Instant analyzedAt,
        List<String> scope,
        List<Suspect> suspects,
        List<MetricDeviation> deviations,
        List<LogEvidence> logEvidence,
        Explanation explanation,
        Instant completedAt,
        GraphSnapshot graph,
        EpisodeAnalysis episode,
        List<CallObservation> callObservations,
        Diagnosis diagnosis,
        Instant firstCompletedAt,
        String algorithmVersion) {

    public AnalysisResult {
        callObservations = callObservations == null ? List.of() : List.copyOf(callObservations);
        scope = scope == null ? List.of() : List.copyOf(scope);
        suspects = suspects == null ? List.of() : List.copyOf(suspects);
        deviations = deviations == null ? List.of() : List.copyOf(deviations);
        logEvidence = logEvidence == null ? List.of() : List.copyOf(logEvidence);
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt, GraphSnapshot graph, EpisodeAnalysis episode,
                          List<CallObservation> callObservations) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, graph, episode,
                callObservations, null, null, null);
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt, GraphSnapshot graph, EpisodeAnalysis episode) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, graph, episode, List.of());
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt, GraphSnapshot graph) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, graph, null);
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, null);
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt, GraphSnapshot graph, EpisodeAnalysis episode,
                          List<CallObservation> callObservations, Instant firstCompletedAt, String algorithmVersion) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, graph, episode,
                callObservations, null, firstCompletedAt, algorithmVersion);
    }

    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence,
                          Explanation explanation, Instant completedAt, GraphSnapshot graph, EpisodeAnalysis episode,
                          List<CallObservation> callObservations, Diagnosis diagnosis) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, completedAt, graph, episode,
                callObservations, diagnosis, null, null);
    }

    /** Старые результаты не содержат достоверного времени завершения. */
    public AnalysisResult(Instant analyzedAt, List<String> scope, List<Suspect> suspects,
                          List<MetricDeviation> deviations, List<LogEvidence> logEvidence, Explanation explanation) {
        this(analyzedAt, scope, suspects, deviations, logEvidence, explanation, null);
    }

    /** Лидирующая гипотеза о сервисе или {@code null}, если сервис не локализован. */
    public String topSuspect() {
        if (diagnosis != null) return diagnosis.source();
        return suspects.isEmpty() ? null : suspects.getFirst().serviceSource();
    }

    /** Машинный вид ответа, выводится из списка подозреваемых и их оценок. */
    public AnswerKind answerKind() {
        return AnswerKind.classify(suspects);
    }
}
