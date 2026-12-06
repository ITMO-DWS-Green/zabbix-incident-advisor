package ru.itmo.advisor.domain.model;

import java.time.Instant;
import java.util.List;

/** Воспроизводимая оценка одного ряда. Пропущенное наблюдение не служит доказательством здоровья. */
public record MetricAssessment(String host, String itemId, String metric, String version,
                               Status status, String reason, MetricBasis basis, Double expectedAtTrigger,
                               Coverage reference, Coverage earlier, Coverage local, Coverage search, Coverage current,
                               Phase currentState, Resolution onsetResolution, TimeWindow trendReference,
                               int referenceHours, int trendHours, boolean trendsUnavailable,
                               List<TimeWindow> incompleteHistory) {
    public MetricAssessment {
        incompleteHistory = List.copyOf(incompleteHistory);
    }

    public MetricAssessment followingTraffic() {
        return new MetricAssessment(host, itemId, metric, version, Status.NO_DEVIATION,
                "Рост счётчика соответствует росту трафика", basis, expectedAtTrigger, reference, earlier, local,
                search, current, currentState, null, trendReference, referenceHours, trendHours, trendsUnavailable,
                incompleteHistory);
    }

    public enum Status { DEVIATION, NO_DEVIATION, INSUFFICIENT_DATA, BASELINE_CONFLICT }
    public enum Phase { DEVIATING, WITHIN_BASELINE, UNKNOWN }
    public enum Resolution { RAW, HOUR }

    /** Занятые равные четверти запрошенного интервала и фактические края наблюдений. */
    public record Coverage(TimeWindow window, int points, int occupiedQuarters, Instant first, Instant last,
                           double maxGapSeconds) { }
}
