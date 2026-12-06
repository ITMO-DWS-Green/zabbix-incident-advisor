package ru.itmo.advisor.app.incident;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.AnalysisLocks;
import ru.itmo.advisor.app.storage.AnalysisLocks.Lease;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;

/** Откладывает разбор, чтобы набрались данные, и выполняет его в своём пуле потоков. */
@Component
public class AnalysisScheduler implements DisposableBean {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisScheduler.class);
    private static final Duration RETRY_DELAY = Duration.ofSeconds(5);

    private final AnalysisService analysis;
    private final IncidentRepository incidents;
    private final AnalysisLocks locks;
    private final Duration delay;
    private final ScheduledExecutorService executor;
    private final Map<UUID, Task> tasks = new HashMap<>();
    private boolean stopping;

    @Autowired
    public AnalysisScheduler(AnalysisService analysis, IncidentRepository incidents, AnalysisLocks locks,
                             AdvisorProperties props) {
        this(analysis, incidents, locks, props.analysis().delay(), newExecutor(props.analysis().threads()));
    }

    AnalysisScheduler(AnalysisService analysis, IncidentRepository incidents, AnalysisLocks locks, Duration delay,
                      ScheduledExecutorService executor) {
        this.analysis = analysis;
        this.incidents = incidents;
        this.locks = locks;
        this.delay = delay;
        this.executor = executor;
    }

    private static ScheduledExecutorService newExecutor(int threads) {
        var executor = new ScheduledThreadPoolExecutor(threads, r -> {
            Thread t = new Thread(r, "analysis");
            t.setDaemon(true);
            return t;
        });
        executor.setRemoveOnCancelPolicy(true);
        return executor;
    }

    public enum Reanalysis { ACCEPTED, BUSY, NOT_FOUND }

    private static final class Task {
        private final Lease reservation;
        private boolean started;
        private boolean needsReschedule;
        private ScheduledFuture<?> future;

        private Task(Lease reservation) {
            this.reservation = reservation;
        }
    }

    public synchronized void scheduleDefault(UUID incidentId) {
        if (stopping) {
            return;
        }
        Task current = tasks.get(incidentId);
        if (current == null) {
            schedule(incidentId, delay, null);
        } else if (current.started) {
            // Ingestion may have invalidated the running revision and left a replacement pending.
            current.needsReschedule = true;
        }
    }

    public synchronized Reanalysis reanalyze(UUID incidentId) {
        Task previous = tasks.get(incidentId);
        if (stopping || (previous != null && (previous.started || previous.reservation != null))) {
            return Reanalysis.BUSY;
        }
        Lease reservation = locks.tryAcquire(incidentId).orElse(null);
        if (reservation == null) {
            return Reanalysis.BUSY;
        }
        boolean scheduled = false;
        try {
            if (!incidents.queueAnalysis(incidentId)) {
                return incidents.find(incidentId).isPresent() ? Reanalysis.BUSY : Reanalysis.NOT_FOUND;
            }
            schedule(incidentId, Duration.ZERO, reservation);
            scheduled = true;
            if (previous != null) {
                previous.future.cancel(false);
            }
            return Reanalysis.ACCEPTED;
        } finally {
            if (!scheduled) {
                reservation.close();
            }
        }
    }

    private void schedule(UUID incidentId, Duration after, Lease reservation) {
        var task = new Task(reservation);
        task.future = executor.schedule(() -> run(incidentId, task), after.toMillis(), TimeUnit.MILLISECONDS);
        tasks.put(incidentId, task);
    }

    /** После перезапуска — доразобрать то, что не успели. */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void resumePending() {
        if (stopping) {
            return;
        }
        int scheduled = 0;
        for (var incident : incidents.findByAnalysisStatus(AnalysisStatus.RUNNING)) {
            if (!tasks.containsKey(incident.id())) {
                try (Lease lease = locks.tryAcquire(incident.id()).orElse(null)) {
                    if (lease != null) {
                        incidents.requeueInterruptedAnalysis(incident.id());
                    }
                }
            }
        }
        for (var incident : incidents.findByAnalysisStatus(AnalysisStatus.PENDING)) {
            if (!tasks.containsKey(incident.id())) {
                schedule(incident.id(), RETRY_DELAY, null);
                scheduled++;
            }
        }
        if (scheduled > 0) {
            LOG.info("Возобновлено разборов после перезапуска: {}", scheduled);
        }
    }

    private void run(UUID incidentId, Task task) {
        synchronized (this) {
            if (tasks.get(incidentId) != task || task.started) {
                return;
            }
            task.started = true;
        }
        boolean retry = false;
        // The shared lease stays held until the last publication attempt returns.
        try (Lease lease = task.reservation != null ? task.reservation : locks.tryAcquire(incidentId).orElse(null)) {
            if (lease != null) {
                analysis.analyze(incidentId);
            } else {
                retry = incidents.find(incidentId)
                        .filter(incident -> incident.analysisStatus() == AnalysisStatus.PENDING).isPresent();
            }
        } catch (RuntimeException e) {
            LOG.error("Сбой разбора {}", incidentId, e);
        } finally {
            synchronized (this) {
                tasks.remove(incidentId, task);
                if (!stopping && (task.needsReschedule || retry)) {
                    schedule(incidentId, task.needsReschedule ? delay : RETRY_DELAY, null);
                }
            }
        }
    }

    @Override
    public synchronized void destroy() {
        stopping = true;
        executor.shutdownNow();
        tasks.entrySet().removeIf(entry -> {
            Task task = entry.getValue();
            if (task.started) {
                return false;
            }
            if (task.reservation != null) {
                try {
                    task.reservation.close();
                } catch (RuntimeException ex) {
                    LOG.error("Сбой освобождения блокировки разбора {}", entry.getKey(), ex);
                }
            }
            return true;
        });
    }
}
