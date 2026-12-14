package ru.itmo.advisor.analysis.metrics;

import static ru.itmo.advisor.analysis.metrics.MetricBaseline.MIN_POINTS;
import static ru.itmo.advisor.analysis.metrics.MetricBaseline.THRESHOLD;
import static ru.itmo.advisor.analysis.metrics.MetricBaseline.coverage;
import static ru.itmo.advisor.analysis.metrics.MetricBaseline.median;
import static ru.itmo.advisor.analysis.metrics.MetricBaseline.seconds;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;
import ru.itmo.advisor.analysis.metrics.MetricBaseline.Level;
import ru.itmo.advisor.analysis.metrics.MetricBaseline.Reference;
import ru.itmo.advisor.analysis.metrics.MetricBaseline.Seasonal;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.MetricAssessment.Phase;
import ru.itmo.advisor.domain.model.MetricAssessment.Resolution;
import ru.itmo.advisor.domain.model.MetricAssessment.Status;
import ru.itmo.advisor.domain.model.MetricBasis;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricKind;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.MetricDeviationDetector;

/** Median/MAD relative to an episode-anchored reference. Only confirmed runs enter ranking. */
public final class RobustDeviationDetector implements MetricDeviationDetector {
    public static final Duration LEAD = IncidentContext.MAX_TRIGGER_LEAD;
    private static final String VERSION = "median-mad/2";
    private static final int RUN = 3;
    private static final double TRAFFIC_TOLERANCE = 1.1;

    @Override
    public List<MetricDeviation> detect(IncidentContext context) {
        return assess(context).deviations();
    }

    @Override
    public Result assess(IncidentContext context) {
        return assess(context.metrics(), context.window(), context.incident().startedAt(), context.symptomStart(), context);
    }

    /** Evaluate an explicit reference/observation split in a replay with no trigger. */
    public List<MetricDeviation> detect(List<MetricSeries> metrics, TimeWindow window, Instant split) {
        return assess(metrics, window, split, split, null).deviations();
    }

    private Result assess(List<MetricSeries> metrics, TimeWindow window, Instant trigger, Instant split,
                          IncidentContext context) {
        List<Candidate> candidates = new ArrayList<>();
        List<MetricAssessment> reports = new ArrayList<>();
        var demand = observationsByHost(metrics, MetricKind.DEMAND);
        var limits = observationsByHost(metrics, MetricKind.CPU_LIMIT);
        for (var series : metrics) {
            var evaluation = new Evaluation(context, series, window, trigger, split, demand.getOrDefault(series.item().host(), Map.of()));
            var outcome = evaluation.kind.localResource()
                    ? evaluation.resource(limits.getOrDefault(series.item().host(), Map.of())) : evaluation.evaluate();
            if (outcome.run() != null) candidates.add(new Candidate(series.item().kind(), evaluation.deviation(outcome.run())));
            reports.add(evaluation.report(outcome));
        }
        Map<String, Double> traffic = trafficFactors(candidates);
        List<MetricDeviation> deviations = new ArrayList<>();
        var following = new java.util.HashSet<MetricDeviation>();
        for (Candidate candidate : candidates) {
            if (followsTraffic(candidate, traffic)) following.add(candidate.deviation());
            else deviations.add(candidate.deviation());
        }
        if (!following.isEmpty()) reports.replaceAll(report -> following.stream().anyMatch(d ->
                d.host().equals(report.host()) && d.itemId().equals(report.itemId())) ? report.followingTraffic() : report);
        deviations.sort(Comparator.comparing(MetricDeviation::startedAt)
                .thenComparing(MetricDeviation::host).thenComparing(MetricDeviation::itemId));
        return new Result(List.copyOf(deviations), List.copyOf(reports));
    }

    private record Candidate(MetricKind kind, MetricDeviation deviation) { }

    private static Map<String, Map<Long, Double>> observationsByHost(List<MetricSeries> metrics, MetricKind kind) {
        var result = new HashMap<String, Map<Long, Double>>();
        metrics.stream().filter(s -> MetricKind.of(s.item()) == kind).forEach(s -> {
            var seconds = result.computeIfAbsent(s.item().host(), ignored -> new HashMap<>());
            s.points().stream().filter(p -> Double.isFinite(p.value()) && p.value() >= 0)
                    .forEach(p -> seconds.merge(p.time().getEpochSecond(), p.value(), Math::max));
        });
        return result;
    }

    /**
     * #110: множитель роста опорного счётчика трафика на хосте. Опорный счётчик — самый крупный по
     * объёму {@link MetricKind#COUNTER} (наибольшее {@code expected}; запросы/байты численно больше
     * счётчика ошибок), а его рост и есть «трафик вырос в N раз». Возвращается {@code host → N}
     * только для роста вверх ({@code N > 1}).
     */
    private static Map<String, Double> trafficFactors(List<Candidate> candidates) {
        Map<String, Double> factors = new HashMap<>();
        Map<String, Double> dominantExpected = new HashMap<>();
        for (Candidate c : candidates) {
            if (c.kind() != MetricKind.COUNTER) {
                continue;
            }
            MetricDeviation d = c.deviation();
            if (!(d.expected() > 0) || !(d.actual() > d.expected())) {
                continue;
            }
            String host = d.host();
            if (d.expected() > dominantExpected.getOrDefault(host, 0.0)) {
                dominantExpected.put(host, d.expected());
                factors.put(host, d.actual() / d.expected());
            }
        }
        return factors;
    }

    /** Счётчик, выросший не быстрее трафика, — объём, а не собственный сбой сервиса (#110). */
    private static boolean followsTraffic(Candidate candidate, Map<String, Double> traffic) {
        if (candidate.kind() != MetricKind.COUNTER) {
            return false;
        }
        MetricDeviation d = candidate.deviation();
        if (!(d.expected() > 0) || !(d.actual() > d.expected())) {
            return false;
        }
        Double factor = traffic.get(d.host());
        return factor != null && d.actual() / d.expected() <= factor * TRAFFIC_TOLERANCE;
    }

    private record Run(Point first, Level expected, double strength, Resolution resolution) { }
    private record Outcome(Status status, String reason, Run run) {
        static Outcome confirmed(Run run) {
            return new Outcome(Status.DEVIATION, run.resolution() == Resolution.HOUR
                    ? "Начало видно с точностью до часа, отклонение подтверждено сырыми значениями"
                    : "Последовательные значения отклонились от опорного уровня в одну сторону", run);
        }
    }

    private static final class Evaluation {
        final IncidentContext context;
        final MetricSeries series;
        final Instant trigger, split;
        final TimeWindow window, search, current;
        final List<Point> points, localPoints;
        final List<TimeWindow> barriers = new ArrayList<>();
        final Reference archive, local;
        final Seasonal seasonal;
        final double maxGap;

        private final MetricKind kind;
        private final Map<Long, Double> requests;
        private ResourceTransition transition;

        Evaluation(IncidentContext context, MetricSeries series, TimeWindow window, Instant trigger, Instant split,
                   Map<Long, Double> requests) {
            this.kind = MetricKind.of(series.item());
            this.requests = requests;
            this.context = context;
            this.series = series;
            this.window = window;
            this.trigger = trigger;
            this.split = split;
            var reference = MetricSeries.referenceBefore(trigger);
            search = new TimeWindow(reference.to(), window.to());
            Instant tail = window.to().minus(Duration.ofMinutes(15));
            current = new TimeWindow(tail.isAfter(trigger) ? tail : trigger, window.to());
            barriers.addAll(series.missingHistory());
            if (context != null && context.episode() != null) context.episode().contextOnly().stream()
                    .filter(s -> s.host().equals(series.item().host()) && s.itemId().equals(series.item().itemId())
                            && s.kind().equals("METRIC")).map(s -> s.interval()).forEach(barriers::add);
            Map<Instant, Double> ordered = new TreeMap<>();
            series.earlier().stream().filter(p -> !p.time().isBefore(reference.from())
                    && p.time().isBefore(window.from())).forEach(p -> insert(ordered, p));
            series.points().stream().filter(p -> window.contains(p.time())).forEach(p -> insert(ordered, p));
            points = ordered.entrySet().stream().filter(e -> barriers.stream().noneMatch(w -> w.contains(e.getKey())))
                    .map(e -> new Point(e.getKey(), e.getValue())).toList();
            Instant localFrom = window.from().isBefore(search.from()) ? search.from() : window.from();
            TimeWindow localWindow = new TimeWindow(localFrom, split);
            localPoints = points.stream().filter(p -> localWindow.contains(p.time())).toList();
            local = MetricBaseline.reference(localWindow, localPoints);
            archive = earlierReference(reference, localWindow.from());
            seasonal = new Seasonal(series.trends(), split, search.from());
            maxGap = 3 * cadence();
        }

        private void insert(Map<Instant, Double> ordered, Point p) {
            boolean missing = kind == MetricKind.LATENCY && requests.getOrDefault(p.time().getEpochSecond(), 1.0) == 0;
            double value = missing || p.value() != kind.boundExpected(p.value()) ? Double.NaN : p.value();
            ordered.merge(p.time(), value, (a, b) -> a.equals(b) ? a : Double.NaN);
        }

        private Reference earlierReference(TimeWindow reference, Instant before) {
            var fixed = MetricBaseline.reference(reference, points);
            if (fixed.fit() != null || fixed.unstable()) return fixed;
            // Short retention or an incomplete first page may still leave a clean earlier hour.
            var prior = points.stream().filter(p -> !p.time().isBefore(reference.to()) && p.time().isBefore(before)).toList();
            for (int i = 0; i < prior.size();) {
                Instant from = prior.get(i).time(), end = from.plus(MetricSeries.REFERENCE_LENGTH);
                var window = new TimeWindow(from, end.isBefore(before) ? end : before);
                int next = i + 1;
                while (next < prior.size() && prior.get(next).time().isBefore(window.to())) next++;
                var candidate = MetricBaseline.reference(window, prior.subList(i, next));
                if (candidate.fit() != null || candidate.unstable()) return candidate;
                i = next;
            }
            return fixed;
        }

        private double cadence() {
            if (local.fit() != null) return local.fit().cadence();
            if (archive.fit() != null) return archive.fit().cadence();
            var gaps = new ArrayList<Double>();
            for (int i = 1; i < points.size(); i++) {
                double gap = seconds(points.get(i - 1).time(), points.get(i).time());
                if (gap > 0) gaps.add(gap);
            }
            return gaps.isEmpty() ? 0 : median(gaps);
        }

        Level independent(Instant time) {
            Level slot = seasonal.at(time);
            return bounded(slot != null || archive.fit() == null ? slot : archive.fit().at(time));
        }

        Level expected(Instant time) {
            Level slot = seasonal.at(time);
            if (slot != null) return bounded(slot);
            return local.fit() != null ? bounded(local.fit().at(time)) : independent(time);
        }

        private Level bounded(Level level) {
            return level == null ? null : new Level(kind.boundExpected(level.center()), level.spread(), level.basis());
        }

        Outcome resource(Map<Long, Double> limits) {
            var episode = points.stream().filter(p -> window.contains(p.time())).toList();
            transition = ResourceTransition.find(kind, episode, split, trigger, maxGap / 3, barriers, requests, limits);
            if (transition == null) {
                var inspected = new TimeWindow(split, window.to());
                if (maxGap <= 0 || episode.size() < MIN_POINTS || coverage(inspected, episode).maxGapSeconds() > maxGap) {
                    return insufficient("Недостаточно непрерывных наблюдений ресурса");
                }
                return new Outcome(Status.NO_DEVIATION, "В ряду нет подтверждённого ресурсного перехода", null);
            }
            var level = new Level(transition.before(), 0, MetricBasis.RAW);
            var first = new Point(transition.onset().time(), transition.observed());
            return new Outcome(Status.DEVIATION, transition.description(), new Run(first, level, transition.strength(), Resolution.RAW));
        }

        Outcome evaluate() {
            boolean seasonalLocal = localPoints.stream().filter(p -> seasonal.at(p.time()) != null).count() >= MIN_POINTS;
            if (disagrees(archive.coverage().window(), seasonal::at)) {
                return conflict("Сырые опорные значения расходятся с историей для этого часа");
            }
            boolean mismatch = disagrees(local.coverage().window(), this::independent);
            if (mismatch || local.unstable() && !seasonalLocal) {
                Run late = lateRun();
                if (late != null) return retrospective(late);
                return conflict("Изменились уровень или разброс до триггера. Привязка смены режима к эпизоду не подтверждена");
            }
            if (archive.unstable() && !seasonalLocal) return conflict("Уровень или разброс раннего опорного интервала неустойчив");
            if (local.fit() == null && !seasonalLocal && independent(trigger) == null) {
                return insufficient("Недостаточно разнесённых по времени наблюдений здорового состояния");
            }
            Run normal = scan(points, this::expected, split, window.to(), maxGap, false, Resolution.RAW);
            if (normal != null) {
                // A left-censored plateau cannot be dated at the first returned raw point.
                boolean missingLocal = local.fit() == null && !seasonalLocal;
                if ((missingLocal || seconds(split, normal.first().time()) <= maxGap) && independent(split) != null) {
                    Run late = lateRun();
                    if (late != null) return retrospective(late);
                    var lastLocal = localPoints.isEmpty() ? null : localPoints.getLast();
                    var priorLevel = lastLocal == null ? null : independent(lastLocal.time());
                    if (priorLevel != null && direction(priorLevel.score(lastLocal.value()))
                            == direction(normal.expected().score(normal.first().value()))) {
                        return conflict("Раннее отклонение не прослеживается до первого события эпизода");
                    }
                }
                if (missingLocal) {
                    var before = points.stream().filter(p -> p.time().isBefore(normal.first().time())).toList();
                    if (before.isEmpty()) return insufficient("Перед первым отклонением нет наблюдаемого перехода");
                    var previous = before.getLast();
                    Level lastLevel = expected(previous.time());
                    if (lastLevel == null || !Double.isFinite(previous.value())
                            || Math.abs(lastLevel.score(previous.value())) > THRESHOLD
                            || seconds(previous.time(), normal.first().time()) > maxGap
                            || blocked(previous.time(), normal.first().time())) {
                        return insufficient("Пропуск истории скрывает начало отклонения");
                    }
                }
                return Outcome.confirmed(normal);
            }
            boolean beforeSearch = archive.fit() != null && !archive.coverage().window().to().isAfter(search.from())
                    && archive.coverage().occupiedQuarters() >= 3;
            if (!beforeSearch && !seasonalLocal) {
                return insufficient("Нет независимой здоровой предыстории для проверки короткой нормы");
            }
            var ordinarySearch = new TimeWindow(split, window.to());
            if (coverage(ordinarySearch, points).maxGapSeconds() > maxGap || series.missingHistory().stream()
                    .anyMatch(w -> w.from().isBefore(ordinarySearch.to()) && ordinarySearch.from().isBefore(w.to()))) {
                return insufficient("В интервале поиска отклонения есть пропуски наблюдений");
            }
            if (phase(this::expected) == Phase.UNKNOWN) {
                return insufficient("Недостаточное покрытие текущей фазы или слишком большой перерыв в наблюдениях");
            }
            return new Outcome(Status.NO_DEVIATION, "Устойчивого отклонения в наблюдаемых значениях не найдено", null);
        }

        private static Outcome insufficient(String reason) { return new Outcome(Status.INSUFFICIENT_DATA, reason, null); }
        private static Outcome conflict(String reason) { return new Outcome(Status.BASELINE_CONFLICT, reason, null); }

        private boolean disagrees(TimeWindow window, Function<Instant, Level> model) {
            List<Double> scores = new ArrayList<>();
            for (var p : points) {
                if (!window.contains(p.time()) || !Double.isFinite(p.value())) continue;
                Level expected = model.apply(p.time());
                if (expected != null) scores.add(expected.score(p.value()));
            }
            if (scores.size() < MIN_POINTS) return false;
            double center = median(scores);
            return Math.abs(center) > THRESHOLD
                    || 1.4826 * median(scores.stream().map(v -> Math.abs(v - center)).toList()) > 4;
        }

        private Run lateRun() {
            Run raw = scan(points, this::independent, search.from(), window.to(), maxGap, true, Resolution.RAW);
            if (raw != null) return raw;
            // The aggregate for the unfinished hour is never used. Require raw confirmation across the seam.
            Instant lastHourEnd = split.truncatedTo(ChronoUnit.HOURS);
            List<Point> hours = seasonal.hours.stream().map(t -> new Point(t.start(), t.avg())).toList();
            Run hourly = scan(hours, seasonal::at, search.from(), lastHourEnd, 3600, true, Resolution.HOUR);
            if (hourly == null) return null;
            int sign = direction(hourly.expected().score(hourly.first().value()));
            var confirmation = points.stream().filter(p -> !p.time().isBefore(lastHourEnd)).toList();
            if (confirmation.isEmpty() || seconds(lastHourEnd, confirmation.getFirst().time()) > 3600
                    || blocked(lastHourEnd, confirmation.getFirst().time())) return null;
            int count = 0;
            Instant previous = null;
            for (var p : confirmation) {
                Level level = seasonal.at(p.time());
                if (level == null || direction(level.score(p.value())) != sign
                        || previous != null && (seconds(previous, p.time()) > maxGap || blocked(previous, p.time()))) return null;
                previous = p.time();
                if (++count >= RUN && !p.time().isBefore(trigger)) return hourly;
            }
            return null;
        }

        private Outcome retrospective(Run late) {
            return attributable() ? Outcome.confirmed(late)
                    : conflict("Смена режима началась до окна симптомов. Первый триггер не указывает на этот ряд");
        }

        private boolean attributable() {
            var item = series.item();
            return context != null && context.incident().problems().stream().anyMatch(p -> {
                if (!trigger.equals(p.startedAt()) || !p.hostNames().contains(item.host())) return false;
                var id = p.tag("itemid");
                if (id.isPresent()) return id.get().value().equals(item.itemId());
                var key = p.tag("metric");
                if (key.isPresent()) return key.get().value().equals(item.key()) || key.get().value().equals(item.itemId());
                String name = item.name();
                if (name == null || name.length() < 4 || context.metricsOf(item.host()).stream()
                        .filter(s -> name.equalsIgnoreCase(s.item().name())).count() != 1) return false;
                var word = Pattern.compile("(?U)(?<!\\w)" + Pattern.quote(name.toLowerCase(Locale.ROOT)) + "(?!\\w)");
                return word.matcher(p.triggerName().toLowerCase(Locale.ROOT)).find();
            });
        }

        /** For a retrospective run, require an observed normal predecessor and continuity to the episode. */
        private Run scan(List<Point> observations, Function<Instant, Level> model, Instant from, Instant until,
                         double gap, boolean retrospective, Resolution resolution) {
            Run run = null;
            Point previous = null;
            int previousSign = 0, count = 0;
            boolean bracketed = false;
            for (var p : observations) {
                if (!p.time().isBefore(until)) break;
                Level level = model.apply(p.time());
                double score = level == null ? Double.NaN : level.score(p.value());
                int sign = direction(score);
                boolean adjacent = previous != null && seconds(previous.time(), p.time()) <= gap
                        && (resolution == Resolution.HOUR || !blocked(previous.time(), p.time()));
                if (p.time().isBefore(from) || sign == 0) {
                    count = 0;
                    run = null;
                } else {
                    if (count == 0 || !adjacent || previousSign != sign) {
                        run = new Run(p, level, Math.abs(score), resolution);
                        count = 0;
                        bracketed = adjacent && previousSign == 0 && Double.isFinite(previous.value())
                                && model.apply(previous.time()) != null;
                    } else if (count < RUN) {
                        run = new Run(run.first(), run.expected(), Math.min(run.strength(), Math.abs(score)), resolution);
                    }
                    count++;
                    if (count >= RUN && seconds(run.first().time(), p.time()) >= gap / 3 && (!retrospective || bracketed && run.first().time().isBefore(split)
                            && resolution == Resolution.RAW && !p.time().isBefore(trigger))) return run;
                }
                previous = p;
                previousSign = sign;
            }
            if (resolution == Resolution.HOUR && count >= RUN && bracketed && previous.time().plusSeconds(3600).equals(until)) {
                return run;
            }
            return null;
        }

        private boolean blocked(Instant a, Instant b) {
            return barriers.stream().anyMatch(w -> a.isBefore(w.to()) && w.from().isBefore(b));
        }

        private static int direction(double score) {
            return !Double.isFinite(score) || Math.abs(score) <= THRESHOLD ? 0 : score > 0 ? 1 : -1;
        }

        private Phase phase(Function<Instant, Level> model) {
            var tail = points.stream().filter(p -> current.contains(p.time())).toList();
            if (tail.size() < RUN || seconds(tail.getLast().time(), current.to()) > maxGap) return Phase.UNKNOWN;
            List<Point> last = tail.subList(tail.size() - RUN, tail.size());
            if (seconds(last.getFirst().time(), last.getLast().time()) < maxGap / 3) return Phase.UNKNOWN;
            Integer sign = null;
            Instant previous = null;
            for (var p : last) {
                Level level = model.apply(p.time());
                if (level == null || !Double.isFinite(level.score(p.value())) || previous != null
                        && (seconds(previous, p.time()) > maxGap || blocked(previous, p.time()))) return Phase.UNKNOWN;
                int next = direction(level.score(p.value()));
                if (sign != null && sign != next) return Phase.UNKNOWN;
                previous = p.time();
                sign = next;
            }
            return sign == 0 ? Phase.WITHIN_BASELINE : Phase.DEVIATING;
        }

        MetricDeviation deviation(Run r) {
            var item = series.item();
            return new MetricDeviation(item.host(), item.itemId(), item.name(), item.units(), r.expected().center(),
                    r.first().value(), r.first().time(), r.strength(), r.expected().basis());
        }

        MetricAssessment report(Outcome outcome) {
            Run run = outcome.run();
            boolean late = run != null && run.first().time().isBefore(split);
            Function<Instant, Level> model = late ? this::independent : this::expected;
            Level level = model.apply(trigger);
            var reference = late || local.fit() == null ? archive : local;
            boolean uncertain = outcome.status() == Status.INSUFFICIENT_DATA || outcome.status() == Status.BASELINE_CONFLICT;
            var basis = transition == null ? reference.coverage() : coverage(transition.reference(), points);
            Double expectedAtTrigger = level == null ? null : level.center();
            Phase currentPhase = uncertain || kind.localResource() ? Phase.UNKNOWN : phase(model);
            if (transition != null) {
                expectedAtTrigger = transition.before();
                currentPhase = transition.phase(points, window.to(), maxGap, barriers);
            }
            return new MetricAssessment(series.item().host(), series.item().itemId(), series.item().name(),
                    kind.localResource() ? "resource-transition/1" : VERSION,
                    outcome.status(), outcome.reason(), run != null ? run.expected().basis() : level == null ? null : level.basis(),
                    uncertain ? null : expectedAtTrigger, basis, archive.coverage(), local.coverage(),
                    coverage(late ? search : new TimeWindow(split, search.to()), points), coverage(current, points), currentPhase,
                    run == null ? null : run.resolution(), seasonal.reference, seasonal.referenceHours, seasonal.hours.size(),
                    series.trendsUnavailable(), series.missingHistory());
        }


    }
}
