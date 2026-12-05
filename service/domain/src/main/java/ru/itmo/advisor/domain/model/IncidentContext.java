package ru.itmo.advisor.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Всё, что известно к моменту разбора. Собирает инфраструктура (ContextLoader в app),
 * бизнес-логика только читает.
 *
 * @param window  окно разбора: от «начала инцидента минус lookback» до момента разбора
 * @param scope   сервисы в разборе: хосты проблемы и их соседи по графу
 */
public record IncidentContext(
        Incident incident,
        TimeWindow window,
        ServiceGraph graph,
        List<String> scope,
        List<MetricSeries> metrics,
        List<LogSeries> logs,
        EpisodeAnalysis episode) {

    public static final Duration MAX_TRIGGER_LEAD = Duration.ofMinutes(5);

    public IncidentContext {
        scope = List.copyOf(scope);
        metrics = List.copyOf(metrics);
        logs = List.copyOf(logs);
    }

    public IncidentContext(Incident incident, TimeWindow window, ServiceGraph graph, List<String> scope,
                           List<MetricSeries> metrics, List<LogSeries> logs) {
        this(incident, window, graph, scope, metrics, logs, null);
    }

    /** Триггер может запаздывать. При короткой истории оставляем половину предыстории для оценки нормы. */
    public Instant symptomStart() {
        return symptomStart(window, incident.startedAt());
    }

    public static Instant symptomStart(TimeWindow window, Instant startedAt) {
        Duration half = Duration.between(window.from(), startedAt).dividedBy(2);
        return startedAt.minus(half.compareTo(MAX_TRIGGER_LEAD) < 0 ? half : MAX_TRIGGER_LEAD);
    }

    public boolean inSymptomWindow(Instant t) {
        return !t.isBefore(symptomStart()) && window.contains(t);
    }

    public MetricKind metricKind(MetricDeviation d) {
        return metrics.stream().filter(s -> s.item().itemId().equals(d.itemId()))
                .map(s -> MetricKind.of(s.item())).findFirst().orElseGet(() -> MetricKind.fromUnits(d.units()));
    }

    public boolean supportsFailure(MetricDeviation d) {
        return inSymptomWindow(d.startedAt()) && metricKind(d).supportsFailure(d.expected(), d.actual());
    }

    /** Evidence from several healthy numeric streams while the health check was missing. */
    public boolean hasCommonCollectionGap() {
        var missing = incident.problems().stream().filter(p -> ProblemSignal.of(p) == ProblemSignal.NO_DATA)
                .flatMap(p -> p.hostNames().stream()).distinct().toList();
        if (missing.size() < 2) return false;
        return missing.stream().allMatch(host -> metricsOf(host).stream()
                .filter(s -> MetricKind.of(s.item()) == MetricKind.DEMAND)
                .flatMap(s -> s.points().stream()).anyMatch(p -> p.value() > 0 && incident.problems().stream()
                        .filter(e -> ProblemSignal.of(e) == ProblemSignal.NO_DATA && e.hostNames().contains(host))
                        .anyMatch(e -> !p.time().isBefore(e.startedAt().minusSeconds(10))
                                && !p.time().isAfter(e.startedAt().plusSeconds(10)) && window.contains(p.time()))));
    }

    public List<MetricSeries> metricsOf(String host) {
        return metrics.stream().filter(m -> m.item().host().equals(host)).toList();
    }

    public List<LogSeries> logsOf(String host) {
        return logs.stream().filter(l -> l.item().host().equals(host)).toList();
    }
}
