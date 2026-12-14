package ru.itmo.advisor.analysis.metrics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import ru.itmo.advisor.domain.model.MetricKind;
import ru.itmo.advisor.domain.model.MetricAssessment.Phase;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;

/** A sampled restart or a sustained rise compared with the same process immediately before the change. */
record ResourceTransition(Point onset, double before, double observed, double strength, double threshold, TimeWindow reference,
                          String description) {
    static ResourceTransition find(MetricKind kind, List<Point> samples, Instant from, Instant trigger,
                                   double cadence, List<TimeWindow> barriers, Map<Long, Double> requests,
                                   Map<Long, Double> cpuLimits) {
        if (cadence <= 0) return null;
        int n = kind == MetricKind.HEAP ? 4 : 3;
        for (int i = 1; i < samples.size(); i++) {
            var p = samples.get(i);
            if (p.time().isBefore(from) || p.time().isBefore(trigger.minusSeconds(90))) continue;
            var previous = samples.get(i - 1);
            if (kind.restartIndicator()) {
                double old = previous.value(), next = p.value();
                boolean transition = switch (kind) {
                    case RECENT_START -> old == 0 && next == 1;
                    case UPTIME -> next < old;
                    case RESTART_COUNT -> next > old;
                    default -> false;
                };
                if (transition && !gap(previous.time(), p.time(), Math.max(60, 3 * cadence), barriers)) {
                    return new ResourceTransition(p, old, next, 10, Double.NaN, new TimeWindow(previous.time(), p.time()),
                            "Зарегистрирована смена состояния процесса");
                }
                continue;
            }
            int until = i + n;
            while (until <= samples.size() && MetricBaseline.seconds(p.time(), samples.get(until - 1).time()) < 10) until++;
            if (until > samples.size()) break;
            var burst = samples.subList(i, until);
            var end = burst.getLast().time();
            if (end.isBefore(trigger.minusSeconds(30))) continue;
            Instant lower = p.time().minusSeconds(Math.max(60, (long) Math.ceil(8 * cadence)));
            int j = i - 1;
            while (j > 0 && !samples.get(j - 1).time().isBefore(lower)) j--;
            var baseline = samples.subList(j, i);
            if (baseline.size() < 5 || MetricBaseline.seconds(baseline.getFirst().time(), p.time()) < 25) continue;
            boolean usable = true;
            for (int k = j; k < until; k++) {
                if (!Double.isFinite(samples.get(k).value()) || k > j && gap(samples.get(k - 1).time(),
                        samples.get(k).time(), 3 * cadence, barriers)) {
                    usable = false;
                    break;
                }
            }
            if (!usable) continue;
            var reference = new TimeWindow(baseline.getFirst().time(), p.time());
            double high = baseline.stream().mapToDouble(Point::value).max().orElseThrow();
            double floor = burst.stream().mapToDouble(Point::value).min().orElseThrow();
            if (floor <= high || kind == MetricKind.HEAP && high <= 0) continue;
            double center = MetricBaseline.median(baseline.stream().map(Point::value).toList());
            double threshold;
            String reason;
            if (kind == MetricKind.HEAP) {
                threshold = 1.35 * high;
                reason = "Нижняя граница занятой кучи устойчиво превысила прежний максимум";
            } else {
                // Growing demand alone can explain a proportional rise in CPU, including on callers.
                double priorRps = medianValue(requests, reference.from(), p.time());
                double activeRps = medianValue(requests, p.time(), end.plusSeconds(1));
                if (priorRps == 0 && activeRps > 0) continue;
                double demandFactor = priorRps > 0 && activeRps > priorRps ? activeRps / priorRps : 1;
                double capacity = medianValue(cpuLimits, reference.from(), end.plusSeconds(1));
                double noise = MetricBaseline.median(baseline.stream().map(v -> Math.abs(v.value() - center)).toList());
                threshold = Math.max(high, Math.max(2 * center, center + 5.2 * noise)) * demandFactor;
                if (threshold == 0 && !Double.isFinite(capacity)) continue;
                if (Double.isFinite(capacity)) threshold = Math.max(threshold, center + capacity * 0.1);
                reason = "Устойчивый рост использования CPU"
                        + (Double.isFinite(priorRps) && Double.isFinite(activeRps) ? " с учётом изменения трафика" : "")
                        + (Double.isFinite(capacity) ? " и выделенной мощности" : "");
            }
            if (floor > threshold) {
                double strength = 3.5 * (floor - center) / Math.max(threshold - center, 1e-9);
                return new ResourceTransition(p, center, MetricBaseline.median(burst.stream().map(Point::value).toList()),
                        strength, threshold, reference, reason);
            }
        }
        return null;
    }

    Phase phase(List<Point> points, Instant until, double maxGap, List<TimeWindow> barriers) {
        // A restart dates an event. Its edge gives no evidence about the continuing health of the new process.
        if (!Double.isFinite(threshold) || points.size() < 3) return Phase.UNKNOWN;
        var tail = points.subList(points.size() - 3, points.size());
        var previous = tail.getFirst().time();
        int above = 0;
        for (var point : tail) {
            if (!Double.isFinite(point.value()) || point.time().isBefore(onset.time())
                    || gap(previous, point.time(), maxGap, barriers)) return Phase.UNKNOWN;
            if (point.value() > threshold) above++;
            previous = point.time();
        }
        if (gap(previous, until, maxGap, barriers)) return Phase.UNKNOWN;
        if (above == 3) return Phase.DEVIATING;
        return above == 0 ? Phase.WITHIN_BASELINE : Phase.UNKNOWN;
    }

    private static double medianValue(Map<Long, Double> data, Instant start, Instant end) {
        var values = new ArrayList<Double>();
        data.forEach((second, value) -> {
            if (second >= start.getEpochSecond() && second < end.getEpochSecond()) values.add(value);
        });
        return values.isEmpty() ? Double.NaN : MetricBaseline.median(values);
    }

    private static boolean gap(Instant a, Instant b, double max, List<TimeWindow> missing) {
        return MetricBaseline.seconds(a, b) > max || missing.stream().anyMatch(w -> a.isBefore(w.to()) && w.from().isBefore(b));
    }
}
