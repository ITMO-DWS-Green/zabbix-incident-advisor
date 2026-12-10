package ru.itmo.advisor.analysis.metrics;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import ru.itmo.advisor.domain.model.MetricAssessment.Coverage;
import ru.itmo.advisor.domain.model.MetricBasis;
import ru.itmo.advisor.domain.model.MetricSeries.HourlyTrend;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;

/** Robust reference fits are made only from observations preceding the episode's search interval. */
final class MetricBaseline {
    static final double THRESHOLD = 3.5;
    static final int MIN_POINTS = 5;

    record Level(double center, double spread, MetricBasis basis) {
        double scale() { return Math.max(spread, Math.max(Math.abs(center) * .05, 1e-9)); }
        double score(double value) { return (value - center) / scale(); }
    }

    record Fit(Instant anchor, Level residual, double slope, double cadence, double span) {
        Level at(Instant time) {
            double elapsed = seconds(anchor, time);
            // A short ramp is evidence for its local rate, not a 48-hour forecast.
            if (slope != 0 && Math.abs(elapsed) > Math.max(900, 2 * span)) return null;
            double center = residual.center() + slope * elapsed;
            return Double.isFinite(center) ? new Level(center, residual.spread(), MetricBasis.RAW) : null;
        }
    }

    record Reference(Coverage coverage, Fit fit, boolean unstable) { }

    static Reference reference(TimeWindow window, List<Point> samples) {
        List<Point> points = samples.stream().filter(p -> window.contains(p.time()) && Double.isFinite(p.value())).toList();
        Coverage coverage = coverage(window, points);
        if (points.size() < MIN_POINTS) return new Reference(coverage, null, false);
        double span = seconds(coverage.first(), coverage.last());
        var gaps = new ArrayList<Double>();
        for (int i = 1; i < points.size(); i++) gaps.add(seconds(points.get(i - 1).time(), points.get(i).time()));
        double cadence = median(gaps);
        if (span < 60 || gaps.stream().anyMatch(gap -> gap > 4 * cadence)) {
            return new Reference(coverage, null, false);
        }
        int mid = points.size() / 2;
        Fit left = fit(points.subList(0, mid), cadence), right = fit(points.subList(mid, points.size()), cadence);
        double distance = seconds(left.anchor(), right.anchor());
        double scale = Math.max(left.residual().scale(), right.residual().scale());
        double change = right.residual().center() - left.residual().center();
        boolean levelBreak = Math.abs(change - (left.slope() + right.slope()) * distance / 2) > THRESHOLD * scale;
        boolean spreadBreak = Math.max(left.residual().spread(), right.residual().spread())
                > 4 * Math.min(left.residual().scale(), right.residual().scale());
        boolean unstable = levelBreak || spreadBreak;
        return new Reference(coverage, unstable ? null : fit(points, cadence), unstable);
    }

    private static Fit fit(List<Point> points, double cadence) {
        Instant anchor = points.get(points.size() / 2).time();
        int count = Math.min(32, points.size());
        var slopes = new ArrayList<Double>();
        for (int i = 0; i < count; i++) {
            var a = points.get(i * (points.size() - 1) / (count - 1));
            for (int j = i + 1; j < count; j++) {
                var b = points.get(j * (points.size() - 1) / (count - 1));
                double slope = (b.value() - a.value()) / seconds(a.time(), b.time());
                if (Double.isFinite(slope)) slopes.add(slope);
            }
        }
        double slope = slopes.isEmpty() ? 0 : median(slopes);
        var adjusted = points.stream().map(p -> p.value() - slope * seconds(anchor, p.time())).toList();
        double span = seconds(points.getFirst().time(), points.getLast().time());
        Level residual = stats(adjusted, MetricBasis.RAW);
        if (!Double.isFinite(residual.center()) || !Double.isFinite(residual.spread())
                || Math.abs(slope) * span <= residual.scale()) {
            return new Fit(anchor, stats(points.stream().map(Point::value).toList(), MetricBasis.RAW), 0, cadence, span);
        }
        return new Fit(anchor, residual, slope, cadence, span);
    }

    static double seconds(Instant from, Instant to) {
        return to.getEpochSecond() - from.getEpochSecond() + (to.getNano() - from.getNano()) * 1e-9;
    }

    static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : sorted.get(n / 2 - 1) / 2 + sorted.get(n / 2) / 2;
    }

    private static Level stats(List<Double> values, MetricBasis basis) {
        double center = median(values);
        return new Level(center, 1.4826 * median(values.stream().map(v -> Math.abs(v - center)).toList()), basis);
    }

    static Coverage coverage(TimeWindow window, List<Point> samples) {
        int quarters = 0, count = 0;
        Instant first = null, last = null;
        double length = seconds(window.from(), window.to()), maxGap = 0;
        for (var p : samples) {
            if (!Double.isFinite(p.value()) || !window.contains(p.time())) continue;
            if (first == null) first = p.time();
            maxGap = Math.max(maxGap, seconds(last == null ? window.from() : last, p.time()));
            last = p.time();
            count++;
            quarters |= 1 << Math.clamp((int) (4 * seconds(window.from(), p.time()) / length), 0, 3);
        }
        maxGap = Math.max(maxGap, last == null ? length : seconds(last, window.to()));
        return new Coverage(window, count, Integer.bitCount(quarters), first, last, maxGap);
    }

    /** Train UTC slots on fully completed hours strictly before the retrospective search. */
    static final class Seasonal {
        private final Map<Integer, Level> weekly = new HashMap<>(), daily = new HashMap<>();
        final List<HourlyTrend> hours;
        final TimeWindow reference;
        final int referenceHours;

        Seasonal(List<HourlyTrend> trends, Instant split, Instant searchFrom) {
            reference = new TimeWindow(split.minus(Duration.ofDays(28)), searchFrom);
            Map<Instant, HourlyTrend> unique = new TreeMap<>();
            trends.stream().filter(t -> t.samples() > 0 && Double.isFinite(t.min()) && Double.isFinite(t.avg())
                            && Double.isFinite(t.max()) && t.min() <= t.avg() && t.avg() <= t.max()
                            && t.start().getEpochSecond() % 3600 == 0 && t.start().getNano() == 0
                            && !t.start().plusSeconds(3600).isAfter(split) && !t.start().isBefore(reference.from()))
                    .forEach(t -> unique.merge(t.start(), t, (a, b) -> a.equals(b) ? a
                            : new HourlyTrend(a.start(), 0, 0, 0, 0)));
            hours = unique.values().stream().filter(t -> t.samples() > 0).toList();
            var training = hours.stream().filter(t -> !t.start().plusSeconds(3600).isAfter(reference.to())).toList();
            referenceHours = training.size();
            Map<Integer, List<HourlyTrend>> weeks = new HashMap<>(), days = new HashMap<>();
            for (var t : training) {
                var hour = t.start().atZone(ZoneOffset.UTC);
                weeks.computeIfAbsent(hour.getDayOfWeek().getValue() * 24 + hour.getHour(), k -> new ArrayList<>()).add(t);
                days.computeIfAbsent(hour.getHour(), k -> new ArrayList<>()).add(t);
            }
            weeks.forEach((key, rows) -> { if (rows.size() >= 3) weekly.put(key, aggregate(rows, MetricBasis.WEEKLY)); });
            days.forEach((key, rows) -> { if (rows.size() >= 7) daily.put(key, aggregate(rows, MetricBasis.DAILY)); });
        }

        private static Level aggregate(List<HourlyTrend> rows, MetricBasis basis) {
            Level means = stats(rows.stream().map(HourlyTrend::avg).toList(), basis);
            double range = median(rows.stream().map(t -> Math.max(t.avg() - t.min(), t.max() - t.avg())).toList());
            return new Level(means.center(), Math.max(means.spread(), range), basis);
        }

        Level at(Instant time) {
            var hour = time.atZone(ZoneOffset.UTC);
            return weekly.getOrDefault(hour.getDayOfWeek().getValue() * 24 + hour.getHour(), daily.get(hour.getHour()));
        }
    }
}
