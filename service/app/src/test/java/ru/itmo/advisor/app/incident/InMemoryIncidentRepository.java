package ru.itmo.advisor.app.incident;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.TimeWindow;

/** Хранилище в памяти для тестов без БД. */
class InMemoryIncidentRepository implements IncidentRepository {

    final Map<UUID, Incident> byId = new LinkedHashMap<>();
    private final Map<Long, Instant> recoveries = new LinkedHashMap<>();

    @Override public void lockIngestion() { }
    @Override public Optional<Instant> pendingRecovery(long id) { return Optional.ofNullable(recoveries.get(id)); }
    @Override public void rememberRecovery(long id, Instant at) { recoveries.putIfAbsent(id, at); }
    @Override public void forgetRecovery(long id) { recoveries.remove(id); }

    @Override
    public List<Incident> overlapping(TimeWindow w) {
        return byId.values().stream().filter(i -> i.startedAt().isBefore(w.to()) && (i.resolvedAt() == null
                || i.resolvedAt().isAfter(w.from()))).toList();
    }

    @Override
    public List<Incident> history(TimeWindow window, List<String> scope, UUID except) {
        return overlapping(window).stream().filter(i -> !i.id().equals(except)
                && (i.hostNames().stream().anyMatch(scope::contains) || (i.analysis() != null
                && i.analysis().scope().stream().anyMatch(scope::contains)))).toList();
    }

    @Override
    public Optional<Incident> previous(UUID currentId, Problem problem, String host) {
        return byId.values().stream().filter(i -> !i.id().equals(currentId)).flatMap(i -> i.problems().stream()
                .filter(p -> p.sameSignal(problem) && p.hostNames().contains(host) && !p.isOpen()
                        && !p.resolvedAt().isAfter(problem.startedAt())).map(p -> Map.entry(p, i)))
                .max(Map.Entry.comparingByKey(Comparator.comparing(Problem::resolvedAt).thenComparingLong(Problem::eventId)))
                .map(Map.Entry::getValue);
    }

    @Override
    public Optional<Incident> nextAfterRecovery(UUID currentId, Problem problem, String host) {
        return byId.values().stream().filter(i -> !i.id().equals(currentId)).flatMap(i -> i.problems().stream()
                .filter(p -> p.sameSignal(problem) && p.hostNames().contains(host) && !p.startedAt().isBefore(problem.resolvedAt()))
                .map(p -> Map.entry(p, i))).min(Map.Entry.comparingByKey(Comparator.comparing(Problem::startedAt)
                        .thenComparingLong(Problem::eventId))).map(Map.Entry::getValue);
    }

    @Override
    public boolean invalidate(UUID id) {
        var existing = byId.get(id);
        if (existing.analysisStatus() == AnalysisStatus.PENDING) return false;
        byId.put(id, existing.revised());
        return true;
    }

    @Override
    public Optional<Incident> createIfAbsent(Incident i) {
        if (i.problems().stream().anyMatch(p -> findByEventId(p.eventId()).isPresent())) {
            return Optional.empty();
        }
        byId.put(i.id(), i);
        return Optional.of(i);
    }

    @Override
    public Optional<Incident> addProblem(UUID incidentId, Problem problem) {
        Incident i = byId.get(incidentId);
        if (i == null || findByEventId(problem.eventId()).isPresent()) {
            return Optional.empty();
        }
        Incident updated = i.withProblem(problem).revised();
        byId.put(incidentId, updated);
        return Optional.of(updated);
    }

    @Override
    public Optional<Incident> find(UUID id) {
        return Optional.ofNullable(byId.get(id));
    }

    @Override
    public Optional<Incident> findByEventId(long e) {
        return byId.values().stream().filter(i -> i.problemEventIds().contains(e)).findFirst();
    }

    @Override
    public List<Incident> analyzedByEventIds(List<Long> ids) {
        return byId.values().stream().filter(i -> i.analysisStatus() == AnalysisStatus.DONE && i.analysis() != null
                && i.problemEventIds().stream().anyMatch(ids::contains)).toList();
    }

    @Override
    public List<Incident> findRecent(int limit) {
        return byId.values().stream().sorted(Comparator.comparing(Incident::startedAt).reversed()).limit(limit).toList();
    }

    @Override
    public List<Incident> findOpen() {
        return byId.values().stream().filter(i -> i.status() == IncidentStatus.OPEN).toList();
    }

    @Override
    public List<Incident> findByAnalysisStatus(AnalysisStatus s) {
        return byId.values().stream().filter(i -> i.analysisStatus() == s).toList();
    }

    @Override
    public List<Incident> findAll() {
        return new ArrayList<>(byId.values());
    }

    @Override
    public List<Incident> findByIds(List<UUID> ids) {
        return byId.values().stream().filter(i -> ids.contains(i.id())).toList();
    }

    @Override
    public void regroup(Incident original, List<Incident> groups, Problem recovered) {
        byId.put(original.id(), groups.getFirst().revised());
        groups.stream().skip(1).forEach(i -> byId.put(i.id(), i));
    }

    @Override
    public synchronized Optional<Incident> claimAnalysis(UUID id) {
        return transition(id, AnalysisStatus.RUNNING, AnalysisStatus.PENDING) ? find(id) : Optional.empty();
    }

    @Override
    public boolean queueAnalysis(UUID id) {
        return transition(id, AnalysisStatus.PENDING, AnalysisStatus.PENDING, AnalysisStatus.DONE,
                AnalysisStatus.FAILED);
    }

    @Override
    public boolean requeueInterruptedAnalysis(UUID id) {
        return transition(id, AnalysisStatus.PENDING, AnalysisStatus.RUNNING);
    }

    private synchronized boolean transition(UUID id, AnalysisStatus next, AnalysisStatus... allowed) {
        Incident i = byId.get(id);
        if (i == null || !List.of(allowed).contains(i.analysisStatus())) {
            return false;
        }
        byId.put(id, with(i, next, i.analysis(), i.analysisError()));
        return true;
    }

    @Override
    public boolean saveAnalysis(UUID id, AnalysisResult r, String comment) {
        Incident i = byId.get(id);
        if (i.revision() != r.episode().revision() || i.analysisStatus() != AnalysisStatus.RUNNING) return false;
        byId.put(id, with(i, AnalysisStatus.DONE, r, null));
        return true;
    }

    @Override
    public void saveFailure(UUID id, long revision, String error) {
        Incident i = byId.get(id);
        if (i.revision() == revision && i.analysisStatus() == AnalysisStatus.RUNNING)
            byId.put(id, with(i, AnalysisStatus.FAILED, i.analysis(), error));
    }

    private static Incident with(Incident i, AnalysisStatus as, AnalysisResult a, String err) {
        return new Incident(i.id(), i.problemEventId(), i.triggerName(), i.severity(), i.hosts(), i.tags(),
                i.startedAt(), i.resolvedAt(), i.status(), as, a, err, i.problems(), i.revision());
    }
}
