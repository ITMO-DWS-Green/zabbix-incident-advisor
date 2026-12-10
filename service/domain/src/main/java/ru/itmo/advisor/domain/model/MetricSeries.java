package ru.itmo.advisor.domain.model;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** points — история в штатном окне эпизода; earlier — отдельная предыстория только для анализа нормы. */
public record MetricSeries(MonitoredItem item, List<Point> points, List<HourlyTrend> trends,
                           List<Point> earlier, List<TimeWindow> missingHistory, boolean trendsUnavailable) {
    public static final Duration ONSET_LOOKBACK = Duration.ofHours(48);
    public static final Duration REFERENCE_LENGTH = Duration.ofHours(1);

    public static TimeWindow referenceBefore(Instant episodeStart) {
        Instant end = episodeStart.minus(ONSET_LOOKBACK);
        return new TimeWindow(end.minus(REFERENCE_LENGTH), end);
    }

    public MetricSeries {
        points = List.copyOf(points);
        trends = trends == null ? List.of() : List.copyOf(trends);
        earlier = earlier == null ? List.of() : List.copyOf(earlier);
        missingHistory = missingHistory == null ? List.of() : List.copyOf(missingHistory);
    }

    public MetricSeries(MonitoredItem item, List<Point> points, List<HourlyTrend> trends) {
        this(item, points, trends, List.of(), List.of(), false);
    }

    public MetricSeries(MonitoredItem item, List<Point> points) {
        this(item, points, List.of());
    }

    public record Point(Instant time, double value) { }

    /** Агрегат за [start, start + 1 час); samples — количество исходных значений. */
    public record HourlyTrend(Instant start, int samples, double min, double avg, double max) { }
}
