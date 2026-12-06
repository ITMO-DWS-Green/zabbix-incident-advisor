package ru.itmo.advisor.domain.model;

import java.time.Instant;
import java.util.List;

/** Версия карты, использованная разбором. Только edges задают направление и расширяют контекст. */
public record GraphSnapshot(Instant asOf, Instant catalogObservedAt, Availability availability,
                            List<Edge> edges, List<Finding> findings, List<String> limitations) {
    public GraphSnapshot {
        edges = List.copyOf(edges);
        findings = List.copyOf(findings);
        limitations = List.copyOf(limitations);
    }

    public enum Availability { AVAILABLE, PARTIAL, UNAVAILABLE }
    public enum Source { HOST_TAG, ADDRESSED_LOG, PARENT_SPAN, METRIC_COINCIDENCE }
    public enum Confidence { HIGH, MEDIUM, LOW }
    public enum Reason { UNKNOWN_TARGET, AMBIGUOUS_TARGET, TAG_CONFLICT, AMBIGUOUS_SPAN, COINCIDENCE }

    public record Edge(String caller, String target, Source source, Instant observedAt,
                       Confidence confidence, String evidence) { }

    /** Для COINCIDENCE host и target — неупорядоченная пара. */
    public record Finding(String host, String target, Source source, Instant observedAt,
                          Confidence confidence, Reason reason, String evidence) { }
}
