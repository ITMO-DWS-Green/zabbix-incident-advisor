package ru.itmo.advisor.app.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import ru.itmo.advisor.analysis.graph.EndpointAliases;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.CallObservation.Kind;
import ru.itmo.advisor.domain.model.CallObservation.Quality;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.ProblemSignal;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.Suspect.Hypothesis;
import ru.itmo.advisor.domain.model.Suspect.Location;
import ru.itmo.advisor.domain.model.Suspect.Telemetry;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;

final class DependencyEvidence {
    private static final Duration CONCURRENT = Duration.ofMinutes(1);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> PATH_ALTERNATIVES = List.of("Сеть или DNS", "Общий прокси");

    private record PatternKey(String host, String item, String pattern) { }
    private record EdgeKey(String caller, String target) { }
    private record CallKey(String caller, String endpoint, String item, Kind kind) { }

    static List<CallObservation> observe(IncidentContext context, Catalog catalog, List<LogEvidence> logs) {
        if (catalog == null || context.logs().isEmpty()) return List.of();
        var aliases = new EndpointAliases(catalog, context.window().to());
        var reader = new GraphLogReader(JSON);
        var selected = logs.stream().filter(LogEvidence::supportsRanking)
                .map(l -> new PatternKey(l.host(), l.itemId(), l.pattern())).collect(Collectors.toSet());
        var shortBaseline = logs.stream().filter(l -> l.assessment() != null
                        && l.assessment().baseline().seconds() < 60)
                .map(l -> new PatternKey(l.host(), l.itemId(), l.pattern())).collect(Collectors.toSet());
        var snapshot = context.graph().snapshot();
        Map<EdgeKey, GraphSnapshot.Edge> edges = new LinkedHashMap<>();
        if (snapshot != null) snapshot.edges().forEach(e -> edges.put(new EdgeKey(e.caller(), e.target()), e));
        Map<CallKey, List<Instant>> observed = new LinkedHashMap<>();
        Map<PatternKey, Set<CallKey>> matches = new LinkedHashMap<>();
        for (var stream : context.logs()) {
            String caller = stream.item().host(), item = stream.item().itemId();
            for (var line : stream.lines()) {
                if (line.time().isBefore(context.symptomStart()) || !context.window().contains(line.time())
                        || stream.missingHistory().stream().anyMatch(w -> w.contains(line.time()))) continue;
                var call = reader.addressed(caller, line.text());
                if (call == null || call.outcome() == GraphLogReader.Outcome.UNKNOWN) continue;
                String endpoint = EndpointAliases.normalize(call.endpoint());
                if (endpoint.isEmpty()) continue;
                Kind kind = Kind.valueOf(call.outcome().name());
                var key = new CallKey(caller, endpoint, item, kind);
                observed.computeIfAbsent(key, k -> new ArrayList<>()).add(line.time());
                var pattern = new PatternKey(caller, item, PatternLogEvidenceExtractor.evidencePattern(line.text()));
                if (failure(kind) && (selected.contains(pattern) || shortBaseline.contains(pattern))) {
                    matches.computeIfAbsent(pattern, k -> new HashSet<>()).add(key);
                }
            }
        }

        var significant = uniqueTargets(matches, selected);
        var weak = uniqueTargets(matches, shortBaseline);
        List<CallObservation> result = new ArrayList<>();
        observed.forEach((key, times) -> {
            var targets = aliases.resolve(key.endpoint()).stream().sorted()
                    .map(h -> new CallObservation.Target(h, aliases.sources(key.endpoint(), h))).toList();
            var edge = targets.size() == 1 ? edges.get(new EdgeKey(key.caller(), targets.getFirst().host())) : null;
            boolean usableEdge = edge != null && edge.confidence() != GraphSnapshot.Confidence.LOW;
            boolean separate = usableEdge && edge.source() != GraphSnapshot.Source.ADDRESSED_LOG;
            Quality quality = targets.size() != 1 ? Quality.UNRESOLVED
                    : usableEdge && (key.kind() == Kind.SUCCESS || failure(key.kind()) && significant.contains(key))
                    ? Quality.CORROBORATING : Quality.CONTEXT;
            // Keep distinct bursts apart so a long gap cannot manufacture temporal agreement.
            Instant first = null, last = null;
            for (Instant at : new TreeSet<>(times)) {
                if (last == null || at.isAfter(last.plus(CONCURRENT))) {
                    if (last != null) result.add(observation(context, key, targets, edge, separate, quality, weak.contains(key),
                            first, last));
                    first = at;
                }
                last = at;
            }
            result.add(observation(context, key, targets, edge, separate, quality, weak.contains(key), first, last));
        });
        return List.copyOf(result);
    }

    private static Set<CallKey> uniqueTargets(Map<PatternKey, Set<CallKey>> matches, Set<PatternKey> eligible) {
        return matches.entrySet().stream().filter(e -> eligible.contains(e.getKey()) && e.getValue().size() == 1)
                .flatMap(e -> e.getValue().stream()).collect(Collectors.toSet());
    }

    private static CallObservation observation(IncidentContext context, CallKey key, List<CallObservation.Target> targets,
                                               GraphSnapshot.Edge edge, boolean separate, Quality quality,
                                               boolean shortBaseline, Instant first, Instant last) {
        if (quality == Quality.CONTEXT && edge != null && edge.confidence() != GraphSnapshot.Confidence.LOW
                && shortBaseline && !last.isBefore(context.incident().startedAt().minus(CONCURRENT))
                && !last.isBefore(first.plusSeconds(5))) {
            quality = Quality.EXPLICIT_FAILURE;
        }
        return new CallObservation(key.caller(), key.endpoint(), targets, first, last, key.kind(), quality,
                key.item(), edge == null ? null : edge.source(), separate);
    }

    static List<Suspect> localize(IncidentContext context, List<MetricDeviation> deviations, List<LogEvidence> logs,
                                  List<CallObservation> calls, List<Suspect> direct) {
        if (context.hasCommonCollectionGap() && context.incident().problems().stream()
                .allMatch(p -> ProblemSignal.of(p) == ProblemSignal.NO_DATA)) return direct;
        Map<String, List<CallObservation>> byTarget = calls.stream().filter(c ->
                        (c.quality() == Quality.CORROBORATING || c.quality() == Quality.EXPLICIT_FAILURE) && failure(c.kind()))
                .collect(Collectors.groupingBy(c -> c.targets().getFirst().host(), LinkedHashMap::new, Collectors.toList()));
        var candidates = new ArrayList<>(direct);
        byTarget.forEach((target, failures) -> {
            var simultaneous = failures.stream().map(pivot -> failures.stream()
                            .filter(c -> pivot.overlaps(c, CONCURRENT) && !c.firstSeen().isAfter(pivot.firstSeen()))
                            .toList())
                    .max(Comparator.comparingLong(group -> group.stream().map(CallObservation::caller).distinct().count()))
                    .orElseThrow();
            var callers = simultaneous.stream().map(CallObservation::caller).distinct().sorted().toList();
            boolean usable = simultaneous.stream().anyMatch(c -> c.quality() == Quality.CORROBORATING);
            if (!usable && callers.size() < 2) return;
            var success = calls.stream().filter(c -> c.kind() == Kind.SUCCESS && c.targets().size() == 1
                            && c.targets().getFirst().host().equals(target)
                            && simultaneous.stream().anyMatch(f -> f.overlaps(c, CONCURRENT)))
                    .map(CallObservation::caller).filter(c -> !callers.contains(c)).distinct().sorted().toList();
            Instant onset = simultaneous.stream().map(CallObservation::firstSeen).min(Comparator.naturalOrder()).orElseThrow();
            boolean directSignal = deviations.stream().anyMatch(d -> d.host().equals(target) && context.supportsFailure(d))
                    || logs.stream().anyMatch(l -> l.host().equals(target) && l.supportsRanking());
            Instant end = simultaneous.stream().map(CallObservation::lastSeen).max(Comparator.naturalOrder()).orElseThrow();
            boolean down = context.incident().problems().stream().anyMatch(p -> p.hostNames().contains(target)
                    && ProblemSignal.of(p) == ProblemSignal.DOWN && !p.startedAt().isAfter(end.plus(CONCURRENT))
                    && (p.resolvedAt() == null || !p.resolvedAt().isBefore(onset)));
            boolean hasData = context.metricsOf(target).stream().flatMap(m -> m.points().stream())
                    .anyMatch(p -> !p.time().isBefore(onset.minusSeconds(5)) && !p.time().isAfter(end))
                    || context.logsOf(target).stream().flatMap(l -> l.lines().stream())
                    .anyMatch(l -> !l.time().isBefore(onset.minusSeconds(5)) && !l.time().isAfter(end));
            Telemetry telemetry = directSignal ? Telemetry.DIRECT_SIGNAL : hasData ? Telemetry.OBSERVED : Telemetry.NO_DATA;
            var reason = new ArrayList<String>();
            reason.add("Адресные ошибки при вызове " + target + " наблюдались у " + String.join(", ", callers));
            if (!success.isEmpty()) reason.add("Успешные вызовы в то же время у " + String.join(", ", success));
            if (!usable) reason.add("Короткая чистая история клиентов ограничивает оценку роста частоты");
            if (telemetry == Telemetry.NO_DATA) reason.add("В это время нет метрик и логов " + target);
            if (telemetry == Telemetry.OBSERVED) reason.add("Есть телеметрия " + target + " без подтверждающего отклонения");

            if (callers.size() >= 2 && success.isEmpty()) {
                Suspect prior = candidates.stream().filter(s -> s.host().equals(target)
                                && (s.hypothesis() == null || s.hypothesis().location() == Location.INSUFFICIENT_DATA))
                        .findFirst().orElse(null);
                if ((directSignal || down) && prior != null) {
                    var explanation = new ArrayList<>(prior.reasons());
                    explanation.addAll(reason);
                    candidates.remove(prior);
                    candidates.add(new Suspect(target, Math.max(0.65, prior.score()), prior.firstDeviationAt(), explanation,
                            new Hypothesis(Location.SERVICE, target, telemetry, List.of())));
                } else {
                    if (prior != null) candidates.remove(prior);
                    candidates.add(new Suspect(target, usable ? 0.39 : 0.35, onset, reason,
                            new Hypothesis(Location.SERVICE, target, telemetry, PATH_ALTERNATIVES)));
                }
            } else {
                for (String caller : callers) {
                    var details = new ArrayList<>(reason);
                    details.add("Доступность сервиса для остальных клиентов требует отдельной проверки");
                    candidates.add(new Suspect(caller, success.isEmpty() ? 0.24 : 0.40, onset, details,
                            new Hypothesis(Location.PATH, target, telemetry, PATH_ALTERNATIVES)));
                }
            }
        });
        if (byTarget.isEmpty() && deviations.isEmpty()) {
            if (logs.stream().noneMatch(LogEvidence::supportsRanking)) {
                // A local Zabbix heap trigger has already evaluated a sustained change in its own metric history.
                var local = Diagnosis.from(direct);
                if (local.kind() == Diagnosis.Kind.SERVICE && context.incident().problems().stream().anyMatch(p ->
                        ProblemSignal.of(p) == ProblemSignal.HEAP_GROWTH && p.hostNames().contains(local.source())
                                && !p.startedAt().isAfter(context.window().to())
                                && !p.startedAt().isAfter(context.incident().startedAt().plus(CONCURRENT)))) return direct;
                if (context.episode() != null && !context.episode().metricAssessments().isEmpty()) {
                    return List.of();
                }
                if (context.metrics().isEmpty() && calls.isEmpty()) {
                    return candidates.stream().filter(s -> s.hypothesis() != null
                            && s.hypothesis().location() == Location.INSUFFICIENT_DATA).toList();
                }
            }
            var callers = calls.stream().filter(c -> c.quality() == Quality.UNRESOLVED && failure(c.kind()))
                    .map(CallObservation::caller).collect(Collectors.toSet());
            candidates.replaceAll(s -> {
                boolean ambiguous = callers.contains(s.host());
                boolean typedTrigger = context.incident().problems().stream().anyMatch(p -> p.hostNames().contains(s.host())
                        && ProblemSignal.of(p) != ProblemSignal.OTHER && ProblemSignal.of(p) != ProblemSignal.NO_DATA);
                if (s.hypothesis() != null || !ambiguous || typedTrigger) return s;
                var reason = new ArrayList<>(s.reasons());
                if (ambiguous) reason.add("Адрес назначения не удалось однозначно связать с сервисом");
                return new Suspect(s.host(), Math.min(0.24, s.score()), s.firstDeviationAt(), reason,
                        new Hypothesis(Location.INSUFFICIENT_DATA, null, null, ambiguous ? PATH_ALTERNATIVES : List.of()));
            });
        }
        candidates.sort(Comparator.comparingDouble(Suspect::score).reversed()
                .thenComparing(Suspect::firstDeviationAt).thenComparing(Suspect::host));
        return List.copyOf(candidates);
    }

    private static boolean failure(Kind kind) {
        return kind == Kind.SERVER_ERROR || kind == Kind.TIMEOUT || kind == Kind.UNREACHABLE;
    }
}
