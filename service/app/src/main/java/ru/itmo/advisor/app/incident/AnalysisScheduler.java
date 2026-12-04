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
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;

/** Откладывает разбор, чтобы набрались данные, и выполняет его в своём пуле потоков. */
@Component
public class AnalysisScheduler implements DisposableBean {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisScheduler.class);

    private final AnalysisService analysis;
    private final IncidentRepository incidents;
    private final Duration delay;
    private final ScheduledExecutorService executor;
    // Keep ownership through publication, even after the result is visible as DONE.
    private final Map<UUID, Task> tasks = new HashMap<>();

    @Autowired
    public AnalysisScheduler(AnalysisService analysis, IncidentRepository incidents, AdvisorProperties props) {
        this(analysis, incidents, props.analysis().delay(), newExecutor(props.analysis().threads()));
    }

    AnalysisScheduler(AnalysisService analysis, IncidentRepository incidents, Duration delay,
                      ScheduledExecutorService executor) {
        this.analysis = analysis;
        this.incidents = incidents;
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
        private final boolean automatic;
        private boolean started;
        private boolean needsReschedule;
        private ScheduledFuture<?> future;

        private Task(boolean automatic) {
            this.automatic = automatic;
        }
    }

    public synchronized void scheduleDefault(UUID incidentId) {
        Task current = tasks.get(incidentId);
        if (current == null) {
            schedule(incidentId, delay, true);
        } else if (current.started) {
            // Ingestion may have invalidated the running revision and left a replacement pending.
            current.needsReschedule = true;
        }
    }

    public synchronized Reanalysis reanalyze(UUID incidentId) {
        Task previous = tasks.get(incidentId);
        if (previous != null && (previous.started || !previous.automatic)) {
            return Reanalysis.BUSY;
        }
        if (!incidents.queueAnalysis(incidentId)) {
            return incidents.find(incidentId).isPresent() ? Reanalysis.BUSY : Reanalysis.NOT_FOUND;
        }
        schedule(incidentId, Duration.ZERO, false);
        if (previous != null) {
            previous.future.cancel(false);
        }
        return Reanalysis.ACCEPTED;
    }

    private void schedule(UUID incidentId, Duration after, boolean automatic) {
        var task = new Task(automatic);
        task.future = executor.schedule(() -> run(incidentId, task), after.toMillis(), TimeUnit.MILLISECONDS);
        tasks.put(incidentId, task);
    }

    /** После перезапуска — доразобрать то, что не успели. */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void resumePending() {
        int scheduled = 0;
        for (var incident : incidents.findByAnalysisStatus(AnalysisStatus.RUNNING)) {
            if (!tasks.containsKey(incident.id()) && incidents.requeueInterruptedAnalysis(incident.id())) {
                schedule(incident.id(), Duration.ofSeconds(5), true);
                scheduled++;
            }
        }
        for (var incident : incidents.findByAnalysisStatus(AnalysisStatus.PENDING)) {
            if (!tasks.containsKey(incident.id())) {
                schedule(incident.id(), Duration.ofSeconds(5), true);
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
        try {
            analysis.analyze(incidentId);
        } catch (RuntimeException e) {
            LOG.error("Сбой разбора {}", incidentId, e);
        } finally {
            synchronized (this) {
                tasks.remove(incidentId, task);
                if (task.needsReschedule) {
                    schedule(incidentId, delay, true);
                }
            }
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
