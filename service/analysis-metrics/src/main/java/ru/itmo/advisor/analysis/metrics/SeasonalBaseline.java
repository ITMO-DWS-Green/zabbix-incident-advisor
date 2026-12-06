package ru.itmo.advisor.analysis.metrics;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeMap;
import ru.itmo.advisor.domain.model.MetricSeries;

/** Устойчивая норма для часа недели (от трёх недель) или часа суток (от семи дней), в UTC. */
public final class SeasonalBaseline {
    public static final Duration LOOKBACK = Duration.ofDays(28);
    private final Instant trainedThrough;
    private final Map<Integer, Stats> weekly = new HashMap<>();
    private final Map<Integer, Stats> daily = new HashMap<>();

    public SeasonalBaseline(List<MetricSeries.HourlyTrend> trends, Instant split) {
        trainedThrough = split;
        Map<Instant, MetricSeries.HourlyTrend> unique = new TreeMap<>();
        trends.stream().filter(t -> t.samples() > 0 && Double.isFinite(t.min())
                        && Double.isFinite(t.avg()) && Double.isFinite(t.max())
                        && t.min() <= t.avg() && t.avg() <= t.max()
                        && t.start().equals(t.start().truncatedTo(ChronoUnit.HOURS))
                        && !t.start().plusSeconds(3600).isAfter(split)
                        && !t.start().isBefore(split.minus(LOOKBACK)))
                .forEach(t -> unique.putIfAbsent(t.start(), t));
        Map<Integer, List<MetricSeries.HourlyTrend>> weeks = new HashMap<>(), days = new HashMap<>();
        unique.values().forEach(t -> {
            var hour = t.start().atZone(ZoneOffset.UTC);
            weeks.computeIfAbsent(hour.getDayOfWeek().getValue() * 24 + hour.getHour(), k -> new ArrayList<>()).add(t);
            days.computeIfAbsent(hour.getHour(), k -> new ArrayList<>()).add(t);
        });
        weeks.forEach((key, rows) -> { if (rows.size() >= 3) weekly.put(key, aggregate(rows)); });
        days.forEach((key, rows) -> { if (rows.size() >= 7) daily.put(key, aggregate(rows)); });
    }

    private static Stats aggregate(List<MetricSeries.HourlyTrend> rows) {
        Stats means = stats(rows.stream().map(MetricSeries.HourlyTrend::avg).toList());
        // Hourly averages hide within-hour variability: do not treat the mean as an exact raw value.
        double range = median(rows.stream().map(t -> Math.max(t.avg() - t.min(), t.max() - t.avg())).toList());
        return new Stats(means.center(), Math.max(means.spread(), range));
    }

    Stats at(Instant time) {
        var hour = time.atZone(ZoneOffset.UTC);
        return weekly.getOrDefault(hour.getDayOfWeek().getValue() * 24 + hour.getHour(), daily.get(hour.getHour()));
    }

    public boolean coversEveryHour() {
        return daily.size() == 24 || weekly.size() == 168;
    }

    /** Прогноз для потока. Точки из обучающего интервала не оцениваем по их собственной истории. */
    public OptionalDouble forecast(Instant time) {
        Stats slot = time.isBefore(trainedThrough) ? null : at(time);
        return slot == null ? OptionalDouble.empty() : OptionalDouble.of(slot.center());
    }

    /** Медиана отдельной недавней выборки для холодного старта; повторная доставка не даёт новых точек. */
    public static OptionalDouble recentMedian(List<MetricSeries.Point> points) {
        Map<Instant, Double> distinct = new TreeMap<>();
        points.stream().filter(p -> Double.isFinite(p.value())).forEach(p -> distinct.putIfAbsent(p.time(), p.value()));
        return distinct.size() < 5 ? OptionalDouble.empty() : OptionalDouble.of(median(List.copyOf(distinct.values())));
    }

    static Stats stats(List<Double> values) {
        double center = median(values);
        return new Stats(center, 1.4826 * median(values.stream().map(v -> Math.abs(v - center)).toList()));
    }

    static double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        int n = sorted.size();
        return n % 2 == 1 ? sorted.get(n / 2) : sorted.get(n / 2 - 1) / 2 + sorted.get(n / 2) / 2;
    }

    record Stats(double center, double spread) { }
}
