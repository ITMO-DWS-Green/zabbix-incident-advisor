package ru.itmo.advisor.analysis.metrics;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.DoubleSummaryStatistics;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;

/** Replay on observations of the same item. Each episode has an independently detected symptom onset. */
public final class ThresholdReplay {
    private static final int MIN_NORMAL = 5;
    // Tolerance of relational operators in Zabbix 7.0.
    private static final double EPSILON = 0.000001;

    public record Episode(UUID incidentId, String eventId, TimeWindow baseline, Instant onset, Instant firedAt,
                          List<Point> history) { }
    public record Evidence(UUID incidentId, String eventId, Instant firedAt, Instant proposedAt,
                           double valueAtAlarm, double valueAtProposedAlarm, long gainSeconds) { }
    public record Estimate(String threshold, long normalSamples, double normalMin, double normalMax,
                           List<Evidence> incidents) { }

    private record Run(Episode episode, DoubleSummaryStatistics normal, List<Point> fault) { }

    private final String operator;
    private final double current;
    private final long windowSeconds;

    public ThresholdReplay(String operator, double current, long windowSeconds) {
        this.operator = operator;
        this.current = current;
        this.windowSeconds = windowSeconds;
    }

    public Optional<Estimate> estimate(List<Episode> episodes) {
        var runs = episodes.stream().map(this::replay).flatMap(Optional::stream).toList();
        if (runs.isEmpty()) return Optional.empty();
        var normal = new DoubleSummaryStatistics();
        runs.forEach(run -> normal.combine(run.normal()));
        boolean high = operator.startsWith(">");
        double edge = high ? normal.getMax() : normal.getMin();

        // Weakest of the pre-alarm peaks that can be distinguished from observed normal behaviour.
        var peaks = runs.stream().map(Run::fault).filter(points -> points.size() > 1)
                .map(points -> points.subList(0, points.size() - 1).stream().mapToDouble(Point::value).summaryStatistics())
                .mapToDouble(stats -> high ? stats.getMax() : stats.getMin())
                .filter(value -> (high ? value - edge : edge - value) > 2 * EPSILON);
        var peak = high ? peaks.min() : peaks.max();
        if (peak.isEmpty()) return Optional.empty();
        double boundary = high ? Math.min(current, peak.getAsDouble()) : Math.max(current, peak.getAsDouble());
        BigDecimal midpoint = BigDecimal.valueOf(edge / 2 + boundary / 2);
        BigDecimal rounded = midpoint.round(new MathContext(6));
        // Preserve narrow separations at large magnitudes when a shorter label would change a crossing.
        BigDecimal threshold = (crosses(edge, rounded.doubleValue()) || !crosses(boundary, rounded.doubleValue())
                ? midpoint : rounded).stripTrailingZeros();
        double candidate = threshold.doubleValue();
        if ((high ? candidate >= current : candidate <= current) || crosses(edge, candidate)) return Optional.empty();

        var evidence = runs.stream().map(run -> evidence(run, candidate)).toList();
        if (evidence.stream().noneMatch(row -> row.gainSeconds() > 0)) return Optional.empty();
        return Optional.of(new Estimate(threshold.toPlainString(), normal.getCount(), normal.getMin(), normal.getMax(),
                evidence));
    }

    private Optional<Run> replay(Episode episode) {
        var history = episode.history().stream().sorted(Comparator.comparing(Point::time)).toList();
        var normal = new DoubleSummaryStatistics();
        var fault = new ArrayList<Point>();
        int baselineCount = 0;
        int first = 0;
        double sum = 0;
        for (int i = 0; i < history.size(); i++) {
            Point p = history.get(i);
            if (p.time().isAfter(episode.firedAt())) break;
            if (!Double.isFinite(p.value()) || (i > 0 && p.time().equals(history.get(i - 1).time()))) {
                return Optional.empty();
            }
            double value = p.value();
            if (windowSeconds > 0) {
                Instant cutoff = p.time().minusSeconds(windowSeconds);
                sum += value;
                while (first < i && !history.get(first).time().isAfter(cutoff)) sum -= history.get(first++).value();
                if (history.getFirst().time().isAfter(cutoff)) continue;
                value = sum / (i - first + 1);
            }
            if (!Double.isFinite(value)) return Optional.empty();
            if (p.time().isBefore(episode.baseline().from())) continue;
            if (p.time().isBefore(episode.onset())) {
                normal.accept(value);
                if (episode.baseline().contains(p.time())) baselineCount++;
            } else {
                fault.add(new Point(p.time(), value));
                if (crosses(value, current)) {
                    // A threshold edited since the incident may no longer reproduce its problem event.
                    if (p.time().getEpochSecond() != episode.firedAt().getEpochSecond() || baselineCount < MIN_NORMAL) {
                        return Optional.empty();
                    }
                    return Optional.of(new Run(episode, normal, fault));
                }
            }
        }
        return Optional.empty();
    }

    private Evidence evidence(Run run, double candidate) {
        var points = run.fault();
        Point actual = points.getLast();
        // An isolated earlier spike that cleared before this alarm is a separate crossing.
        int start = points.size() - 1;
        while (start > 0 && crosses(points.get(start - 1).value(), candidate)) start--;
        Point proposed = points.get(start);
        return new Evidence(run.episode().incidentId(), run.episode().eventId(), run.episode().firedAt(),
                proposed.time(), actual.value(), proposed.value(), Duration.between(proposed.time(), actual.time()).toSeconds());
    }

    private boolean crosses(double value, double threshold) {
        return switch (operator) {
            case ">" -> value > threshold + EPSILON;
            case ">=" -> value >= threshold - EPSILON;
            case "<" -> value < threshold - EPSILON;
            case "<=" -> value <= threshold + EPSILON;
            default -> throw new IllegalArgumentException("Unsupported comparison " + operator);
        };
    }
}
