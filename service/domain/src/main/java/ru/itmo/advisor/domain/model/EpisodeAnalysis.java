package ru.itmo.advisor.domain.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Какие наблюдения разрешено использовать в этой версии разбора. Все интервалы полуоткрытые. */
public record EpisodeAnalysis(long revision, List<Long> problemEventIds, TimeWindow loadWindow,
                              TimeWindow baselineWindow, TimeWindow symptomWindow,
                              List<Relation> previous, List<ContextSignal> contextOnly,
                              List<MetricAssessment> metricAssessments) {
    public EpisodeAnalysis {
        problemEventIds = List.copyOf(problemEventIds);
        previous = List.copyOf(previous);
        contextOnly = List.copyOf(contextOnly);
        metricAssessments = metricAssessments == null ? List.of() : List.copyOf(metricAssessments);
    }

    public EpisodeAnalysis(long revision, List<Long> problemEventIds, TimeWindow loadWindow,
                           TimeWindow baselineWindow, TimeWindow symptomWindow, List<Relation> previous,
                           List<ContextSignal> contextOnly) {
        this(revision, problemEventIds, loadWindow, baselineWindow, symptomWindow, previous, contextOnly, List.of());
    }

    public EpisodeAnalysis withMetricAssessments(List<MetricAssessment> assessments) {
        return new EpisodeAnalysis(revision, problemEventIds, loadWindow, baselineWindow, symptomWindow,
                previous, contextOnly, assessments);
    }

    public record Relation(UUID incidentId, long previousEventId, long currentEventId, String host,
                           Instant recoveredAt, String kind, String reason) {
        @JsonProperty(value = "href", access = JsonProperty.Access.READ_ONLY)
        public String href() {
            return "/api/incidents/" + incidentId;
        }
    }

    /** Строки/точки с этим происхождением доступны как контекст и исключены из нормы и ранжирования. */
    public record ContextSignal(UUID incidentId, String host, String itemId, String kind, String pattern, TimeWindow interval,
                                String reason, int observations) { }
}
