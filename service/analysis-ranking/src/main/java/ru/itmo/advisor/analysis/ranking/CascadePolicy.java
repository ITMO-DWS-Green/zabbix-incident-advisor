package ru.itmo.advisor.analysis.ranking;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.stream.Collectors;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.AnswerKind;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ProblemSignal;
import ru.itmo.advisor.domain.port.CauseSymptomPolicy;

/** Требуем наблюдаемую цепочку отказов. Одного соседства в графе недостаточно. */
public final class CascadePolicy implements CauseSymptomPolicy {
    private static final Duration CONCURRENT = Duration.ofMinutes(1);

    @Override
    public List<Recommendation> recommend(Incident incident) {
        var result = incident.analysis();
        if (incident.analysisStatus() != AnalysisStatus.DONE || incident.resolvedAt() != null || result == null || result.episode() == null
                || result.episode().revision() != incident.revision()
                || !result.episode().problemEventIds().equals(incident.problemEventIds())
                || result.answerKind() != AnswerKind.SINGLE_SOURCE || result.diagnosis() == null
                || result.diagnosis().kind() != Diagnosis.Kind.SERVICE
                || !result.diagnosis().equals(Diagnosis.from(result.suspects()))) return List.of();

        var first = result.suspects().getFirst();
        if (!Double.isFinite(first.score()) || (first.hypothesis() != null
                && first.hypothesis().alternatives() != null && !first.hypothesis().alternatives().isEmpty())) {
            return List.of();
        }
        String source = result.diagnosis().source();
        if (source == null || source.isBlank()) return List.of();
        // Не выбираем первое событие хоста: лог, аномалия и 5xx могут открыться вместе.
        var roots = incident.problems().stream().filter(p -> p.hostNames().equals(List.of(source)))
                .filter(p -> switch (ProblemSignal.of(p)) {
                    case SERVER_ERRORS, LATENCY, DOWN -> true;
                    default -> false;
                }).toList();
        if (roots.size() != 1 || !roots.getFirst().isOpen()) return List.of();
        Problem root = roots.getFirst();
        Map<String, String> paths = new HashMap<>();
        paths.put(source, source);
        Set<String> timeouts = new HashSet<>();
        int before;
        do {
            before = paths.size();
            for (var call : result.callObservations()) {
                if (!failure(call, root)) continue;
                String path = paths.get(call.targets().getFirst().host());
                if (path == null) continue;
                paths.putIfAbsent(call.caller(), call.caller() + " → " + path);
                if (call.kind() == CallObservation.Kind.TIMEOUT) timeouts.add(call.caller());
            }
        } while (paths.size() > before);

        record Signal(String host, ProblemSignal kind) { }
        var symptoms = incident.problems().stream().filter(Problem::isOpen)
                .filter(p -> p.eventId() != root.eventId() && p.hosts().size() == 1)
                .filter(p -> ProblemSignal.of(p) == ProblemSignal.SERVER_ERRORS
                        || (ProblemSignal.of(p) == ProblemSignal.LATENCY && timeouts.contains(p.hostNames().getFirst())))
                .filter(p -> Duration.between(root.startedAt(), p.startedAt()).abs().compareTo(CONCURRENT) <= 0)
                .filter(p -> !p.hostNames().contains(source) && paths.containsKey(p.hostNames().getFirst()))
                .collect(Collectors.groupingBy(p -> new Signal(p.hostNames().getFirst(), ProblemSignal.of(p))));
        return symptoms.values().stream().filter(group -> group.size() == 1).map(List::getFirst)
                .map(p -> new Recommendation(root.eventId(), p.eventId(), paths.get(p.hostNames().getFirst())))
                .toList();
    }

    private static boolean failure(CallObservation call, Problem root) {
        if (call.targets().size() != 1 || (call.quality() != CallObservation.Quality.CORROBORATING
                && call.quality() != CallObservation.Quality.EXPLICIT_FAILURE)) return false;
        if (call.lastSeen().isBefore(root.startedAt().minus(CONCURRENT))
                || call.firstSeen().isAfter(root.startedAt().plus(CONCURRENT))) return false;
        return switch (call.kind()) {
            case SERVER_ERROR, TIMEOUT, UNREACHABLE -> true;
            default -> false;
        };
    }
}
