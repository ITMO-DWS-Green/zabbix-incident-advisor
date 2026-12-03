package ru.itmo.advisor.app.incident;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.model.ZabbixEvent;
import ru.itmo.advisor.domain.port.IncidentMergePolicy;

/** Один путь для коннектора и догона. Границы эпизодов определяются временем события в Zabbix. */
@Service
public class IncidentService {
    private final IncidentRepository incidents;
    private final AnalysisScheduler scheduler;
    private final IncidentMergePolicy merge;
    private final ServiceGraphCache graph;
    private final AdvisorProperties.Analysis analysis;

    public IncidentService(IncidentRepository incidents, AnalysisScheduler scheduler, IncidentMergePolicy merge,
                           ServiceGraphCache graph, AdvisorProperties properties) {
        this.incidents = incidents;
        this.scheduler = scheduler;
        this.merge = merge;
        this.graph = graph;
        this.analysis = properties.analysis();
    }

    @Transactional
    public void onEvents(List<ZabbixEvent> events) {
        if (events.isEmpty()) return;
        incidents.lockIngestion();
        Set<UUID> scheduled = new LinkedHashSet<>();
        Set<Long> changed = new LinkedHashSet<>();
        // При одинаковом времени закрываем старую проблему до открытия следующей.
        for (ZabbixEvent e : events.stream().sorted(Comparator.comparing(ZabbixEvent::time)
                .thenComparing(ZabbixEvent::isProblem).thenComparingLong(ZabbixEvent::eventid)).toList()) {
            if (e.isProblem()) onProblem(Problem.of(e), scheduled, changed);
            else if (e.problemEventId() != null) onRecovery(e.problemEventId(), e.time(), scheduled, changed);
        }
        changed.forEach(id -> refreshRelated(id, scheduled));
        if (scheduled.isEmpty()) return;
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { scheduled.forEach(scheduler::scheduleDefault); }
            });
        } else {
            scheduled.forEach(scheduler::scheduleDefault);
        }
    }

    private void onProblem(Problem observation, Set<UUID> scheduled, Set<Long> changed) {
        long id = observation.eventId();
        if (incidents.findByEventId(id).isPresent()) return;
        Optional<Instant> recovery = incidents.pendingRecovery(id);
        Problem problem = recovery.filter(t -> !t.isBefore(observation.startedAt()))
                .map(observation::recoveredAt).orElse(observation);
        Instant start = problem.startedAt();
        // +1 мкс включает правую границу окна в запросе PostgreSQL.
        var window = new TimeWindow(start, start.plus(merge.window().abs()).plusNanos(1000));
        var target = merge.mergeInto(problem, incidents.overlapping(window), graph.get());
        if (target.isPresent()) {
            Incident previous = target.get();
            if (incidents.addProblem(previous.id(), problem).isPresent()) {
                reschedule(previous, scheduled);
                changed.add(id);
            }
        } else {
            incidents.createIfAbsent(Incident.open(UUID.randomUUID(), problem)).ifPresent(i -> {
                scheduled.add(i.id());
                changed.add(id);
            });
        }
        if (recovery.isPresent()) incidents.forgetRecovery(id);
    }

    private void onRecovery(long eventId, Instant at, Set<UUID> scheduled, Set<Long> changed) {
        var existing = incidents.findByEventId(eventId);
        if (existing.isEmpty()) {
            incidents.rememberRecovery(eventId, at);
            return;
        }
        Incident original = existing.get();
        Problem p = original.problems().stream().filter(x -> x.eventId() == eventId).findFirst().orElseThrow();
        if (!p.isOpen() || at.isBefore(p.startedAt())) return;
        Problem recovered = p.recoveredAt(at);
        List<Problem> problems = original.problems().stream().map(x -> x.eventId() == eventId ? recovered : x).toList();
        List<Incident> groups = partition(original, problems, recovered);
        incidents.regroup(original, groups, recovered);
        changed.add(eventId);
        reschedule(original, scheduled);
        groups.stream().skip(1).forEach(i -> scheduled.add(i.id()));
    }

    /** Поздний отдельный эпизод может уточнить уже выданное объяснение другого инцидента. */
    private void refreshRelated(long eventId, Set<UUID> scheduled) {
        Incident owner = incidents.findByEventId(eventId).orElseThrow();
        Problem p = owner.problems().stream().filter(x -> x.eventId() == eventId).findFirst().orElseThrow();
        var end = p.isOpen() ? p.startedAt() : p.resolvedAt();
        var window = new TimeWindow(p.startedAt(), end.plus(analysis.lookback()).plusNanos(1000));
        Set<UUID> affected = new LinkedHashSet<>();
        for (Incident i : incidents.history(window, p.hostNames(), owner.id())) {
            var result = i.analysis();
            if (i.analysisStatus() == AnalysisStatus.RUNNING || (result != null &&
                    (result.episode() == null || result.episode().loadWindow().to().isAfter(p.startedAt())))) {
                affected.add(i.id());
            }
        }
        if (!p.isOpen()) {
            for (String host : p.hostNames()) {
                incidents.nextAfterRecovery(owner.id(), p, host).ifPresent(i -> affected.add(i.id()));
            }
        }
        for (UUID id : affected) {
            if (incidents.invalidate(id)) scheduled.add(id);
        }
    }

    /** Позднее OK может относиться к моменту до уже принятого повторного PROBLEM. Сохраняем ID первой части. */
    private List<Incident> partition(Incident original, List<Problem> problems, Problem recovered) {
        if (problems.stream().noneMatch(p -> p.eventId() != recovered.eventId()
                && !p.startedAt().isBefore(recovered.resolvedAt()))) {
            return List.of(original.withProblems(problems));
        }
        List<Incident> groups = new ArrayList<>();
        for (Problem p : problems) {
            if (groups.isEmpty()) {
                groups.add(original.withProblems(List.of(p)));
            } else if (p.startedAt().isBefore(recovered.resolvedAt())) {
                groups.set(0, groups.getFirst().withProblem(p));
            } else {
                var target = merge.mergeInto(p, groups, graph.get());
                if (target.isPresent()) {
                    int pos = groups.indexOf(target.get());
                    groups.set(pos, target.get().withProblem(p));
                } else {
                    groups.add(Incident.open(UUID.randomUUID(), p));
                }
            }
        }
        return groups;
    }

    private static void reschedule(Incident previous, Set<UUID> scheduled) {
        // У PENDING уже есть отложенный запуск; после перезапуска его подберёт resumePending.
        if (previous.analysisStatus() != AnalysisStatus.PENDING) scheduled.add(previous.id());
    }
}
