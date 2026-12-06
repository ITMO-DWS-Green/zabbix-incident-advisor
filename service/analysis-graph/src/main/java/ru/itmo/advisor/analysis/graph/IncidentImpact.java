package ru.itmo.advisor.analysis.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Suspect;

/** Зависимые сервисы по карте на момент разбора и проблемы текущего эпизода на каждом из них. */
public record IncidentImpact(Status status, String source, List<AffectedService> services) {
    public enum Status { AVAILABLE, PARTIAL, NO_GRAPH, NO_SERVICE_SOURCE, STALE_ANALYSIS }

    public record AffectedService(String host, int distance, List<ProblemRef> problems) { }
    public record ProblemRef(long eventId, String triggerName) { }

    public static IncidentImpact assess(Incident incident) {
        AnalysisResult analysis = incident.analysis();
        if (analysis == null) return null;
        // Миграция присвоила ранее сохранённым инцидентам первую версию.
        long analyzedRevision = analysis.episode() == null ? 1 : analysis.episode().revision();
        if (analyzedRevision != incident.revision()) {
            return new IncidentImpact(Status.STALE_ANALYSIS, null, List.of());
        }
        String source = analysis.topSuspect();
        if (source == null || source.isBlank() || !hasServiceSource(analysis, source)) {
            return new IncidentImpact(Status.NO_SERVICE_SOURCE, null, List.of());
        }
        GraphSnapshot graph = analysis.graph();
        if (graph == null || graph.availability() == GraphSnapshot.Availability.UNAVAILABLE) {
            return new IncidentImpact(Status.NO_GRAPH, source, List.of());
        }

        Map<String, Integer> distances = dependentDistances(graph, source);
        Map<String, List<ProblemRef>> problems = new HashMap<>();
        for (var problem : incident.problems()) {
            var ref = new ProblemRef(problem.eventId(), problem.triggerName());
            problem.hostNames().stream().distinct().filter(distances::containsKey)
                    .forEach(host -> problems.computeIfAbsent(host, k -> new ArrayList<>()).add(ref));
        }
        var services = distances.entrySet().stream()
                .map(e -> new AffectedService(e.getKey(), e.getValue(),
                        List.copyOf(problems.getOrDefault(e.getKey(), List.of()))))
                .sorted(Comparator.comparingInt(AffectedService::distance).thenComparing(AffectedService::host))
                .toList();
        Status status = graph.availability() == GraphSnapshot.Availability.PARTIAL ? Status.PARTIAL : Status.AVAILABLE;
        return new IncidentImpact(status, source, services);
    }

    private static boolean hasServiceSource(AnalysisResult analysis, String source) {
        var hypothesis = analysis.suspects().getFirst().hypothesis();
        if (hypothesis != null) return hypothesis.location() == Suspect.Location.SERVICE;
        // В старых разборах хост триггера мог быть первым кандидатом даже при полном отсутствии данных.
        return analysis.deviations().stream().anyMatch(d -> source.equals(d.host()))
                || analysis.logEvidence().stream().anyMatch(l -> source.equals(l.host()) && l.supportsRanking());
    }

    private static Map<String, Integer> dependentDistances(GraphSnapshot graph, String source) {
        Map<String, List<String>> callers = new HashMap<>();
        for (var edge : graph.edges()) {
            callers.computeIfAbsent(edge.target(), k -> new ArrayList<>()).add(edge.caller());
        }
        Map<String, Integer> distances = new HashMap<>();
        var queue = new ArrayDeque<String>();
        distances.put(source, 0);
        queue.add(source);
        while (!queue.isEmpty()) {
            String target = queue.remove();
            int distance = distances.get(target) + 1;
            for (String caller : callers.getOrDefault(target, List.of())) {
                if (distances.putIfAbsent(caller, distance) == null) queue.add(caller);
            }
        }
        distances.remove(source);
        return distances;
    }
}
