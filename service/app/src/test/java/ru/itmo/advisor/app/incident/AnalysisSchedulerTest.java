package ru.itmo.advisor.app.incident;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.app.api.IncidentController;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.AnalysisLocks;
import ru.itmo.advisor.app.storage.AnalysisLocks.Lease;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.CauseSymptomPolicy;
import ru.itmo.advisor.domain.port.LogEvidenceExtractor;
import ru.itmo.advisor.domain.port.SuspectRanker;
import ru.itmo.advisor.domain.port.ZabbixWriter;

class AnalysisSchedulerTest {

    private record Queued(Runnable callback, long delayMillis, ScheduledFuture<?> future) { }

    private final InMemoryIncidentRepository incidents = new InMemoryIncidentRepository();
    private final ScheduledExecutorService executor = mock(ScheduledExecutorService.class);
    private final ZabbixWriter zabbix = mock(ZabbixWriter.class);
    private final AnalysisLocks locks = mock(AnalysisLocks.class);
    private final List<Queued> queued = new ArrayList<>();

    @BeforeEach
    void captureTimers() {
        Set<java.util.UUID> held = ConcurrentHashMap.newKeySet();
        when(locks.tryAcquire(any())).thenAnswer(call -> {
            java.util.UUID id = call.getArgument(0);
            return held.add(id) ? Optional.<Lease>of(() -> held.remove(id)) : Optional.empty();
        });
        when(executor.schedule(any(Runnable.class), anyLong(), eq(MILLISECONDS))).thenAnswer(call -> {
            ScheduledFuture<?> future = mock(ScheduledFuture.class);
            queued.add(new Queued(call.getArgument(0), call.getArgument(1), future));
            return future;
        });
    }

    @Test
    void simultaneousRequestsReplaceInitialTimerAndKeepTheIncidentBusyThroughPublication() throws Exception {
        var id = incidents.createIfAbsent(incident(84, "database", "5xx", START)).orElseThrow().id();
        var requestReady = new CountDownLatch(2);
        var submitRequests = new CountDownLatch(1);
        var loadStarted = new CountDownLatch(1);
        var finishLoad = new CountDownLatch(1);
        var publishStarted = new CountDownLatch(1);
        var finishPublish = new CountDownLatch(1);
        var runs = new AtomicInteger();
        var publications = new AtomicInteger();
        var scheduler = scheduler(new AnalysisServiceTest.FakeSource() {
            @Override
            public IncidentContext load(Incident incident, ServiceGraph graph, Instant now) {
                if (runs.incrementAndGet() == 1) {
                    loadStarted.countDown();
                    await(finishLoad);
                }
                return super.load(incident, graph, now);
            }
        });
        doAnswer(call -> {
            if (publications.incrementAndGet() == 1) {
                publishStarted.countDown();
                await(finishPublish);
            }
            return null;
        }).when(zabbix).comment(eq(84L), anyString());
        var controller = new IncidentController(incidents, mock(FeedbackRepository.class), scheduler, Clock.systemUTC());
        scheduler.scheduleDefault(id);
        Queued initial = queued.getFirst();
        assertThat(initial.delayMillis()).isEqualTo(60_000);

        try (var workers = Executors.newFixedThreadPool(2)) {
            try {
                Callable<HttpStatusCode> request = () -> {
                    requestReady.countDown();
                    await(submitRequests);
                    return controller.reanalyze(id).getStatusCode();
                };
                var first = workers.submit(request);
                var second = workers.submit(request);
                await(requestReady);
                submitRequests.countDown();
                assertThat(List.of(first.get(10, SECONDS), second.get(10, SECONDS)))
                        .containsExactlyInAnyOrder(HttpStatus.ACCEPTED, HttpStatus.CONFLICT);
                assertThat(queued).hasSize(2);
                verify(initial.future()).cancel(false);

                Queued manual = queued.getLast();
                assertThat(manual.delayMillis()).isZero();
                var worker = workers.submit(manual.callback());
                await(loadStarted);
                assertThat(controller.reanalyze(id).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                finishLoad.countDown();
                await(publishStarted);
                assertThat(controller.reanalyze(id).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
                finishPublish.countDown();
                worker.get(10, SECONDS);

                assertThat(controller.reanalyze(id).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
                // A cancelled or already completed callback can arrive while a newer request is pending.
                initial.callback().run();
                manual.callback().run();
                assertThat(runs.get()).isEqualTo(1);
                assertThat(publications.get()).isEqualTo(1);
                assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.PENDING);

                queued.getLast().callback().run();
                assertThat(runs.get()).isEqualTo(2);
                assertThat(publications.get()).isEqualTo(2);
                assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
            } finally {
                submitRequests.countDown();
                finishLoad.countDown();
                finishPublish.countDown();
            }
        }
    }

    @Test
    void restartRecoversInterruptedAndPendingRunsOnce() {
        var interrupted = incidents.createIfAbsent(incident(841, "database", "interrupted", START)).orElseThrow().id();
        var pending = incidents.createIfAbsent(incident(842, "orders", "pending", START)).orElseThrow().id();
        assertThat(incidents.claimAnalysis(interrupted)).isPresent();
        var scheduler = scheduler(new AnalysisServiceTest.FakeSource());

        scheduler.resumePending();
        scheduler.resumePending();
        assertThat(queued).hasSize(2);
        queued.forEach(task -> task.callback().run());

        verify(zabbix).comment(eq(841L), anyString());
        verify(zabbix).comment(eq(842L), anyString());
        assertThat(incidents.find(interrupted).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(incidents.find(pending).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
    }

    @Test
    void aNewRevisionArrivingDuringAnalysisIsProcessedAfterTheCurrentTask() {
        var id = incidents.createIfAbsent(incident(843, "database", "5xx", START)).orElseThrow().id();
        var runs = new AtomicInteger();
        var schedulerRef = new AtomicReference<AnalysisScheduler>();
        var scheduler = scheduler(new AnalysisServiceTest.FakeSource() {
            @Override
            public IncidentContext load(Incident incident, ServiceGraph graph, Instant now) {
                if (runs.incrementAndGet() == 1) {
                    assertThat(incidents.invalidate(id)).isTrue();
                    schedulerRef.get().scheduleDefault(id);
                    schedulerRef.get().scheduleDefault(id);
                    assertThat(queued).hasSize(1);
                }
                return super.load(incident, graph, now);
            }
        });
        schedulerRef.set(scheduler);
        scheduler.scheduleDefault(id);
        queued.getFirst().callback().run();

        assertThat(queued).hasSize(2);
        assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.PENDING);
        verifyNoInteractions(zabbix);

        queued.getLast().callback().run();
        assertThat(runs.get()).isEqualTo(2);
        verify(zabbix).comment(eq(843L), anyString());
        var finished = incidents.find(id).orElseThrow();
        assertThat(finished.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(finished.analysis().episode().revision()).isEqualTo(finished.revision());
    }

    private AnalysisScheduler scheduler(ContextSource source) {
        var props = new AdvisorProperties(null, null, null, null, null, null);
        var analysis = new AnalysisService(incidents, source, new TagServiceGraphProvider(),
                context -> List.of(), mock(LogEvidenceExtractor.class),
                mock(SuspectRanker.class), (context, suspects, deviations, logs) -> new Explanation("5xx", "", "test"),
                mock(CauseSymptomPolicy.class), zabbix, props, Clock.fixed(START.plusSeconds(120), ZoneOffset.UTC),
                AnalysisServiceTest.immediateDelivery(incidents, zabbix), mock(AdvisorMetrics.class));
        return new AnalysisScheduler(analysis, incidents, locks, Duration.ofSeconds(60), executor);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
