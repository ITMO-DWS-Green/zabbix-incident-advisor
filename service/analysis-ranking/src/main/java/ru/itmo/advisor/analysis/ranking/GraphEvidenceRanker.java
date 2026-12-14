package ru.itmo.advisor.analysis.ranking;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ProblemSignal;
import ru.itmo.advisor.domain.model.Suspect.Hypothesis;
import ru.itmo.advisor.domain.model.Suspect.Location;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.port.SuspectRanker;

/** Explainable heuristic, not a calibrated probability. Edges point from caller to dependency. */
public final class GraphEvidenceRanker implements SuspectRanker {
    private static final Duration CLOCK_TOLERANCE = Duration.ofSeconds(60);

    private final ReviewCalibration calibration;

    public GraphEvidenceRanker() {
        this((id, before, signals) -> Map.of());
    }

    public GraphEvidenceRanker(ReviewCalibration calibration) {
        this.calibration = calibration;
    }

    @Override
    public List<Suspect> rank(IncidentContext context, List<MetricDeviation> deviations, List<LogEvidence> logs) {
        return rank(context, deviations, logs, List.of());
    }

    @Override
    public List<Suspect> rank(IncidentContext context, List<MetricDeviation> deviations, List<LogEvidence> logs,
                              List<CallObservation> calls) {
        Set<String> scope = new HashSet<>(context.scope());
        scope.addAll(context.incident().hostNames());
        var problems = context.incident().problems();
        boolean onlyMonitoring = !problems.isEmpty() && problems.stream().allMatch(p -> ProblemSignal.of(p) == ProblemSignal.NO_DATA);
        if (onlyMonitoring && context.incident().hostNames().stream().distinct().count() > 1) {
            String reason = context.hasCommonCollectionGap()
                    ? "Одновременный пропуск проверок доступности при продолжающемся трафике. Возможен сбой сбора данных"
                    : "Одновременный пропуск проверок доступности нескольких сервисов. Источник по этим событиям неизвестен";
            return insufficient(context, reason);
        }
        Map<String, Evidence> evidence = new TreeMap<>();
        for (Problem p : problems) {
            if (triggerStrength(p) <= 0 || p.startedAt().isAfter(context.window().to())) continue;
            for (String host : p.hostNames()) {
                Evidence e = evidence.computeIfAbsent(host, k -> new Evidence());
                e.triggers.add(p);
                e.observeOnset(p.startedAt());
            }
        }
        for (MetricDeviation d : deviations) {
            if (scope.contains(d.host()) && inEpisode(context, d) && context.metricKind(d).supportsFailure(d.expected(), d.actual())
                    && Double.isFinite(d.score()) && d.score() > 0) {
                if (context.metricKind(d).localResource()) {
                    var component = context.graph().neighbourhood(d.host(), Integer.MAX_VALUE);
                    boolean followsIncident = problems.stream().anyMatch(p -> p.hostNames().stream().anyMatch(component::contains)
                            && d.startedAt().isAfter(p.startedAt().plus(CLOCK_TOLERANCE)));
                    if (followsIncident) continue;
                }
                Evidence e = evidence.computeIfAbsent(d.host(), k -> new Evidence());
                e.metrics.add(d);
                e.observeOnset(d.startedAt());
            }
        }
        for (LogEvidence log : logs) {
            if (log.supportsRanking() && scope.contains(log.host()) && log.count() > 0
                    && (log.newInWindow() ? context.inSymptomWindow(log.firstSeen()) : context.window().contains(log.firstSeen()))) {
                Evidence e = evidence.computeIfAbsent(log.host(), k -> new Evidence());
                e.logs.add(log);
                // An existing pattern's first line does not date its increase in frequency.
                Instant onset = log.newInWindow() ? log.firstSeen() : context.incident().startedAt();
                e.observeOnset(onset);
            }
        }
        // A server error returned by a known peer and a measured failure at its caller are distinct observations.
        for (CallObservation call : calls) {
            Evidence caller = evidence.get(call.caller());
            if (caller == null || !call.independentEdge()
                    || call.kind() != CallObservation.Kind.SERVER_ERROR || call.quality() != CallObservation.Quality.CORROBORATING
                    || call.targets().size() != 1) continue;
            String target = call.targets().getFirst().host();
            if (!scope.contains(target) || target.equals(call.caller())) continue;
            boolean responseMetric = caller.metrics.stream().anyMatch(d -> switch (context.metricKind(d)) {
                case ERROR_FRACTION, ERROR_PERCENT, LATENCY -> !d.startedAt().isBefore(call.firstSeen().minus(CLOCK_TOLERANCE))
                        && !d.startedAt().isAfter(call.lastSeen().plus(CLOCK_TOLERANCE));
                default -> false;
            });
            boolean otherSucceeded = calls.stream().anyMatch(other -> other.kind() == CallObservation.Kind.SUCCESS
                    && !other.caller().equals(call.caller()) && other.targets().size() == 1
                    && target.equals(other.targets().getFirst().host()) && call.overlaps(other, CLOCK_TOLERANCE));
            if (!responseMetric || otherSucceeded) continue;
            Evidence peer = evidence.computeIfAbsent(target, k -> new Evidence());
            peer.observers.add(call.caller());
            peer.observeOnset(call.firstSeen());
        }
        if (evidence.isEmpty()) {
            return insufficient(context, "Хост проблемы; подтверждений в метриках и логах нет");
        }
        var votes = calibration.votesBefore(context.incident().id(), context.incident().startedAt(),
                ReviewCalibration.signals(deviations, logs, null));
        Map<String, Set<String>> dependencies = new HashMap<>();
        evidence.keySet().forEach(h -> dependencies.put(h, reachable(context.graph(), h)));
        var localEvidence = new HashSet<String>();
        evidence.forEach((host, e) -> {
            boolean errorRate = e.metrics.stream().anyMatch(d -> switch (context.metricKind(d)) {
                case ERROR_FRACTION, ERROR_PERCENT -> true;
                default -> false;
            });
            boolean independentMetricAndLog = !e.metrics.isEmpty() && e.logs.stream().anyMatch(LogEvidence::newInWindow);
            if (!e.triggers.isEmpty() || errorRate || independentMetricAndLog
                    || e.metrics.stream().anyMatch(d -> context.metricKind(d).localResource())) localEvidence.add(host);
        });
        List<Suspect> result = new ArrayList<>();
        evidence.forEach((host, e) -> {
            // Compare timing within a connected component, not against an unrelated earlier incident.
            Set<String> component = context.graph().neighbourhood(host, Integer.MAX_VALUE);
            boolean typedComponent = component.stream().map(evidence::get)
                    .anyMatch(candidate -> candidate != null && !candidate.triggers.isEmpty());
            boolean causal = !typedComponent || localEvidence.contains(host);
            Instant earliest = evidence.entrySet().stream().filter(x -> component.contains(x.getKey()))
                    .map(x -> x.getValue().first).min(Comparator.naturalOrder()).orElse(e.first);
            double timing = 1 / (1 + Math.max(0, Duration.between(earliest, e.first).toMillis() / 1000.0) / 120);
            double strength = e.metrics.stream().mapToDouble(d -> d.score() / (d.score() + 3.5)
                    * weight(votes, ReviewCalibration.metricKey(d))).max().orElse(0);
            double trigger = e.triggers.stream().mapToDouble(GraphEvidenceRanker::triggerStrength).max().orElse(0);
            // A simultaneous change of the same resource in a peer is not specific to this source.
            var resource = e.metrics.stream().filter(d -> context.metricKind(d).localResource())
                    .filter(d -> evidence.entrySet().stream().filter(entry -> !host.equals(entry.getKey()) && component.contains(entry.getKey()))
                            .flatMap(entry -> entry.getValue().metrics.stream()).noneMatch(peer ->
                                    context.metricKind(peer) == context.metricKind(d)
                                    && Duration.between(peer.startedAt(), d.startedAt()).abs().compareTo(CLOCK_TOLERANCE) <= 0))
                    .max(Comparator.comparingDouble(MetricDeviation::score));
            double logWeight = e.logs.stream().mapToDouble(l -> Math.min(1, Math.log1p(l.count()) / Math.log(101))
                    * (l.newInWindow() ? 1 : 0.5) * weight(votes, ReviewCalibration.logKey(l))).max().orElse(0);
            List<String> explained = new ArrayList<>(), causes = new ArrayList<>();
            evidence.forEach((other, o) -> {
                if (other.equals(host)) return;
                boolean otherDepends = dependencies.get(other).contains(host);
                boolean hostDepends = dependencies.get(host).contains(other);
                // A cycle supplies no directional evidence. An older unrelated deviation must not
                // veto a dependency that explains a newer metric or log onset on the same host.
                if (causal && otherDepends && !hostDepends && !e.recentOnsetFor(o).isAfter(o.latestOnset.plus(CLOCK_TOLERANCE))) explained.add(other);
                if ((!typedComponent || localEvidence.contains(other))
                        && hostDepends && !otherDepends && !o.recentOnsetFor(e).isAfter(e.latestOnset.plus(CLOCK_TOLERANCE))) causes.add(other);
            });
            double topology = (double) explained.size() / (explained.size() + 1);
            double local = resource.isPresent() ? Math.max(trigger, 0.45) : trigger;
            double score = Math.max(0, Math.min(1, 0.25 * timing + 0.20 * strength + 0.15 * logWeight
                    + local + 0.32 * topology - (causes.isEmpty() || resource.isPresent() ? 0 : typedComponent ? 0.32 : 0.20)));
            List<String> reasons = new ArrayList<>();
            reasons.add(e.first.equals(earliest) ? "Первые признаки сбоя в своей группе связей: " + e.first
                    : "Первые признаки сбоя: " + e.first);
            e.triggers.stream().sorted(Comparator.comparing(Problem::startedAt).thenComparingLong(Problem::eventId)).limit(3)
                    .forEach(p -> reasons.add("Событие Zabbix " + p.eventId() + " (" + ProblemSignal.of(p)
                            + ") в " + p.startedAt() + ": " + p.triggerName()));
            e.metrics.stream().sorted(Comparator.comparingDouble(MetricDeviation::score).reversed()
                            .thenComparing(MetricDeviation::itemId)).limit(3)
                    .forEach(d -> reasons.add(d.metric() + ": " + number(d.expected()) + " → " + number(d.actual())
                            + " " + d.units() + "; сила отклонения " + number(d.score())));
            resource.ifPresent(d -> {
                var first = problems.stream().min(Comparator.comparing(Problem::startedAt).thenComparingLong(Problem::eventId));
                String firstEvent = first.filter(p -> !p.hostNames().contains(host))
                        .map(p -> ". Первое событие " + p.eventId() + " зарегистрировано на " + String.join(", ", p.hostNames()))
                        .orElse("");
                reasons.add("Локальный признак на " + host + ": " + d.metric() + " в " + d.startedAt()
                        + " (" + number(d.expected()) + " → " + number(d.actual()) + " " + d.units() + ")" + firstEvent);
            });
            if (!explained.isEmpty()) reasons.add("От сервиса зависят " + String.join(", ", explained)
                    + "; направление связей и время новых признаков согласуются с распространением сбоя");
            if (!causes.isEmpty()) reasons.add("Возможный симптом сбоя зависимости: " + String.join(", ", causes));
            e.logs.stream().sorted(Comparator.comparingInt(LogEvidence::count).reversed()
                            .thenComparing(LogEvidence::pattern)).limit(2)
                    .forEach(l -> reasons.add("В логах " + l.count() + " записей"
                            + (l.newInWindow() ? " нового шаблона: " : " шаблона: ") + shortText(l.pattern())));
            if (e.metrics.stream().anyMatch(d -> weight(votes, ReviewCalibration.metricKey(d)) < 1)
                    || e.logs.stream().anyMatch(l -> weight(votes, ReviewCalibration.logKey(l)) < 1)) {
                reasons.add("Вес повторяющихся признаков снижен по прошлым оценкам инженеров");
            }
            if (!e.observers.isEmpty()) reasons.add("Ответ 5xx на исходящий вызов подтверждён клиентами"
                    + " с локальным отклонением метрики: " + String.join(", ", e.observers));
            result.add(new Suspect(host, score, e.first, reasons));
        });
        result.sort(Comparator.comparingDouble(Suspect::score).reversed()
                .thenComparing(Suspect::firstDeviationAt).thenComparing(Suspect::host));
        return result;
    }

    private static double triggerStrength(Problem problem) {
        return switch (ProblemSignal.of(problem)) {
            case DOWN, HEAP_GROWTH -> 0.37;
            case CLIENT_ERRORS -> 0.28;
            case SERVER_ERRORS, LATENCY -> 0.23;
            case NO_DATA, OTHER -> 0;
        };
    }

    private static List<Suspect> insufficient(IncidentContext context, String reason) {
        return context.incident().hostNames().stream().distinct().sorted()
                .map(h -> new Suspect(h, 0.1, context.incident().startedAt(), List.of(reason),
                        new Hypothesis(Location.INSUFFICIENT_DATA, null, null, List.of()))).toList();
    }

    private static double weight(Map<String, ReviewCalibration.Votes> votes, String key) {
        var signal = votes.get(key);
        return signal == null ? 1.0 : signal.weight();
    }

    private static boolean inEpisode(IncidentContext context, MetricDeviation deviation) {
        if (context.inSymptomWindow(deviation.startedAt())) return true;
        return context.episode() != null && context.episode().metricAssessments().stream().anyMatch(a ->
                a.status() == MetricAssessment.Status.DEVIATION && a.host().equals(deviation.host())
                        && a.itemId().equals(deviation.itemId()) && a.search().window().contains(deviation.startedAt()));
    }

    private static Set<String> reachable(ServiceGraph graph, String host) {
        Set<String> seen = new HashSet<>();
        ArrayDeque<String> queue = new ArrayDeque<>(graph.dependencies(host));
        while (!queue.isEmpty()) {
            String current = queue.remove();
            if (seen.add(current)) queue.addAll(graph.dependencies(current));
        }
        seen.remove(host);
        return seen;
    }

    private static Instant earlier(Instant a, Instant b) { return a == null || b.isBefore(a) ? b : a; }
    private static String number(double n) { return String.format(java.util.Locale.ROOT, "%.3g", n); }
    private static String shortText(String text) { return text.length() > 160 ? text.substring(0, 157) + "..." : text; }

    private static final class Evidence {
        private Instant first;
        private Instant latestOnset;
        private final List<MetricDeviation> metrics = new ArrayList<>();
        private final List<LogEvidence> logs = new ArrayList<>();
        private final Set<String> observers = new TreeSet<>();

        private void observeOnset(Instant onset) {
            first = earlier(first, onset);
            if (latestOnset == null || onset.isAfter(latestOnset)) latestOnset = onset;
        }
        private Instant recentOnsetFor(Evidence client) {
            // A fresh local signal can account for a new caller symptom even when the caller
            // also has an older observation. An older trigger on the source can remain active.
            return triggers.stream().filter(p -> p.resolvedAt() == null || !p.resolvedAt().isBefore(client.first))
                    .map(Problem::startedAt).min(Comparator.naturalOrder()).orElse(first);
        }

        private final List<Problem> triggers = new ArrayList<>();
    }
}
