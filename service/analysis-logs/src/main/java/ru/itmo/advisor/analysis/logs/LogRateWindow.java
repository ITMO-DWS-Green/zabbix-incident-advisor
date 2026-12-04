package ru.itmo.advisor.analysis.logs;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import ru.itmo.advisor.domain.model.LogEvidence.Period;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.TimeWindow;

/** Half-open minute bins anchored at the start of each period; masked time contributes no exposure. */
final class LogRateWindow {
    private record Bin(double seconds, int count) {
        double rate() { return count * 60 / seconds; }
    }

    private final List<Bin> bins = new ArrayList<>();
    final Period period;

    LogRateWindow(TimeWindow window, List<TimeWindow> clean, List<Instant> lines, Traffic traffic) {
        int count = 0;
        double seconds = 0;
        var volume = new Volume();
        int index = 0;
        for (Instant from = window.from(); from.isBefore(window.to()); from = from.plusSeconds(60)) {
            Instant to = min(from.plusSeconds(60), window.to());
            double exposure = 0;
            int binCount = 0;
            for (var span : clean) {
                Instant start = max(from, span.from()), end = min(to, span.to());
                if (!start.isBefore(end)) continue;
                exposure += seconds(start, end);
                traffic.accumulate(start, end, volume);
                while (index < lines.size() && lines.get(index).isBefore(start)) index++;
                while (index < lines.size() && lines.get(index).isBefore(end)) {
                    binCount++;
                    index++;
                }
            }
            bins.add(new Bin(exposure, binCount));
            seconds += exposure;
            count += binCount;
        }
        Double requests = seconds > 0 && volume.coverage >= 0.8 * seconds && volume.requests > 0
                ? volume.requests * seconds / volume.coverage : null;
        period = new Period(count, seconds, seconds > 0 ? 60 * count / seconds : null, requests,
                requests == null ? null : count / requests,
                requests != null && volume.errorCoverage == volume.coverage ? volume.errors / volume.requests : null);
    }

    double spread() {
        if (period.seconds() == 0) return 0;
        double variance = 0;
        for (var b : bins) {
            if (b.seconds > 0) variance += b.seconds * Math.pow(b.rate() - period.perMinute(), 2);
        }
        return Math.sqrt(variance / period.seconds());
    }

    int longestRun(double threshold) {
        int run = 0, longest = 0;
        for (var b : bins) {
            run = b.seconds >= 30 && b.rate() >= threshold ? run + 1 : 0;
            longest = Math.max(longest, run);
        }
        return longest;
    }

    static List<TimeWindow> clean(TimeWindow window, List<TimeWindow> sortedMasks) {
        var spans = new ArrayList<TimeWindow>();
        Instant cursor = window.from();
        for (var mask : sortedMasks) {
            if (!mask.from().isBefore(window.to())) break;
            if (cursor.isBefore(mask.from())) spans.add(new TimeWindow(cursor, mask.from()));
            cursor = max(cursor, mask.to());
        }
        if (cursor.isBefore(window.to())) spans.add(new TimeWindow(cursor, window.to()));
        return spans;
    }

    private static double seconds(Instant from, Instant to) { return Duration.between(from, to).toNanos() / 1e9; }
    private static Instant min(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private static Instant max(Instant a, Instant b) { return a.isAfter(b) ? a : b; }

    private static final class Volume {
        double coverage, requests, errors, errorCoverage;
    }

    /** Stand polls the last one-second request count and 5xx fraction together every five seconds. */
    static final class Traffic {
        private final NavigableMap<Instant, Double> rps = new TreeMap<>(), errors = new TreeMap<>();

        Traffic(List<MetricSeries> metrics) {
            for (var series : metrics) {
                var target = switch (series.item().key()) {
                    case "testserver.rps" -> rps;
                    case "testserver.error_rate" -> errors;
                    default -> null;
                };
                if (target != null) {
                    for (var p : series.points()) target.put(p.time(), p.value());
                }
            }
        }

        private void accumulate(Instant start, Instant end, Volume v) {
            for (var p : rps.subMap(start.minusSeconds(5), false, end, false).entrySet()) {
                double rate = p.getValue();
                if (!Double.isFinite(rate) || rate < 0) continue;
                Instant t = p.getKey();
                Instant next = rps.higherKey(t);
                Instant until = min(end, t.plusSeconds(5));
                if (next != null) until = min(until, next);
                double covered = seconds(max(start, t), until);
                if (covered <= 0) continue;
                v.coverage += covered;
                v.requests += rate * covered;
                Double fraction = errors.get(t);
                if (fraction != null && fraction >= 0 && fraction <= 1) {
                    v.errors += fraction * rate * covered;
                    v.errorCoverage += covered;
                }
            }
        }
    }
}
