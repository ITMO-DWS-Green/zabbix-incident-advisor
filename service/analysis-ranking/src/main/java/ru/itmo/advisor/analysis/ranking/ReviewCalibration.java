package ru.itmo.advisor.analysis.ranking;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;

/** История инженерных оценок только для тех метрик и шаблонов, которые есть в текущем разборе. */
@FunctionalInterface
public interface ReviewCalibration {
    record Votes(int confirmed, int rejected) {
        /** Три независимых инцидента нужны до первой поправки. Максимальное снижение веса — вдвое. */
        public double weight() {
            int total = confirmed + rejected;
            if (total < 3 || confirmed >= rejected) return 1.0;
            return 1.0 - 0.5 * (rejected - confirmed) / total;
        }
    }

    Map<String, Votes> votesBefore(UUID incidentId, Instant before, Collection<String> signals);

    static String metricKey(MetricDeviation metric) { return "metric:" + metric.metric(); }
    static String logKey(LogEvidence log) { return "log:" + log.pattern(); }

    static Set<String> signals(List<MetricDeviation> metrics, List<LogEvidence> logs, String host) {
        Set<String> signals = new HashSet<>();
        metrics.stream().filter(d -> host == null || host.equals(d.host()))
                .filter(d -> d.metric() != null && !d.metric().isBlank() && d.score() > 0 && Double.isFinite(d.score()))
                .map(ReviewCalibration::metricKey).forEach(signals::add);
        logs.stream().filter(l -> host == null || host.equals(l.host()))
                .filter(l -> l.supportsRanking() && l.count() > 0 && l.pattern() != null && !l.pattern().isBlank())
                .map(ReviewCalibration::logKey).forEach(signals::add);
        return signals;
    }
}
