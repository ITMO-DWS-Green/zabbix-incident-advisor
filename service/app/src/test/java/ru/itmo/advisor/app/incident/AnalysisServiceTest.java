package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.context;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.evaluation.TimeOverlapEvaluator;
import ru.itmo.advisor.analysis.explain.TemplateExplanationWriter;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.analysis.ranking.NoCauseSymptomPolicy;
import ru.itmo.advisor.app.api.IncidentController;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.domain.fixtures.CascadeFixture;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.ExplanationWriter;
import ru.itmo.advisor.domain.port.LlmClient;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.llm.AuditSink;
import ru.itmo.advisor.llm.AuditingLlmClient;
import ru.itmo.advisor.llm.LlmException;
import ru.itmo.advisor.llm.MaskingLlmClient;
import ru.itmo.advisor.llm.StubLlmClient;
import ru.itmo.advisor.zabbix.ZabbixApi;

/**
 * Конвейер на подделках: каскад «database тормозит → orders и gateway ошибаются».
 * Пример, как тестировать свою бизнес-логику без Zabbix и БД.
 */
class AnalysisServiceTest {

    private final InMemoryIncidentRepository incidents = spy(new InMemoryIncidentRepository());
    private final AdvisorMetrics metrics = new AdvisorMetrics(new SimpleMeterRegistry());
    private final List<String> comments = new ArrayList<>();

    @Test
    void cascadeFromDatabaseIsTracedToDatabaseAndCommentedInZabbix() {
        Incident incident = incident(42, "gateway", "gateway: доля 5xx выше 10%", START);
        incidents.createIfAbsent(incident);

        service(new FakeSource()).analyze(incident.id());

        assertThat(metrics.snapshot().analyses()).isOne();
        Incident analyzed = incidents.find(incident.id()).orElseThrow();
        assertThat(analyzed.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(analyzed.analysis().topSuspect()).isEqualTo("database");
        assertThat(AnalysisService.analysisComment(analyzed, analyzed.analysis()))
                .doesNotContain("[source:");
        var sourceIncident = incident(43, "database", "database: доля 5xx выше 10%", START);
        assertThat(AnalysisService.analysisComment(sourceIncident, analyzed.analysis()))
                .startsWith("[source:database:43] ").contains("→");
        assertThat(analyzed.analysis().deviations()).filteredOn(d -> d.host().equals("database"))
                .singleElement().satisfies(d -> assertThat(d.startedAt()).isEqualTo(START.minusSeconds(240)));
        assertThat(analyzed.analysis().suspects().getFirst().reasons())
                .anyMatch(r -> r.contains("gateway, orders"));
        assertThat(analyzed.analysis().scope()).contains("gateway", "orders", "database");
        assertThat(analyzed.analysis().deviations()).extracting(MetricDeviation::host)
                .containsExactly("database", "orders", "gateway");
        assertThat(analyzed.analysis().deviations().get(0).startedAt()).isEqualTo(CascadeFixture.FAULT_START);
        assertThat(comments).singleElement().asString()
                .startsWith(AnalysisService.COMMENT_PREFIX).contains("database");
    }

    @Test
    void savesAnalysisAndPublishesTemplateWhenLlmFails() {
        Incident incident = incident(42, "gateway", "gateway: доля 5xx выше 10%", START);
        incidents.createIfAbsent(incident);
        LlmClient model = mock(LlmClient.class);
        when(model.enabled()).thenReturn(true);
        when(model.complete(any())).thenThrow(new LlmException("LLM ответила HTTP 503"));
        List<AuditSink.Entry> audit = new ArrayList<>();
        var client = new MaskingLlmClient(new AuditingLlmClient(model, audit::add));
        var writer = new TemplateExplanationWriter(client);

        service(new FakeSource(), Clock.fixed(START.plusSeconds(120), ZoneOffset.UTC), writer, () -> { })
                .analyze(incident.id());

        Incident analyzed = incidents.find(incident.id()).orElseThrow();
        assertThat(analyzed.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(analyzed.analysisError()).isNull();
        var result = analyzed.analysis();
        assertThat(result.topSuspect()).isEqualTo("database");
        assertThat(result.suspects()).extracting(Suspect::host).contains("database");
        assertThat(result.deviations()).extracting(MetricDeviation::host).containsExactly("database", "orders", "gateway");
        assertThat(result.logEvidence()).anySatisfy(log -> {
            assertThat(log.host()).isEqualTo("database");
            assertThat(log.example()).contains("Deadlock detected");
        });
        assertThat(result.explanation().generatedBy()).isEqualTo("template");
        assertThat(result.explanation().summary()).contains("database");
        assertThat(comments).containsExactly(AnalysisService.COMMENT_PREFIX + result.explanation().summary());
        assertThat(audit).singleElement().satisfies(entry -> {
            assertThat(entry.purpose()).isEqualTo("explain");
            assertThat(entry.error()).contains("HTTP 503");
            assertThat(entry.request()).contains("HOST_").doesNotContain("database");
        });
    }

    @Test
    void longSummaryKeepsRoutingAndEvidenceThroughZabbixComment() {
        var incident = incident(43, "database", "5xx", START);
        var metrics = List.of(
                new MetricDeviation("database", "1", "latency", "ms", 100, 500, START, 5),
                new MetricDeviation("database", "2", "x".repeat(2000), "s", 200, 600, START, 4),
                new MetricDeviation("database", "3", "errors", "rpm", 300, 700, START, 3));
        var result = new AnalysisResult(START, List.of("database"),
                List.of(new Suspect("database", 1, START, List.of())), metrics, List.of(),
                new Explanation("🔥".repeat(2000), "", "template"));
        String marker = AnalysisCommentDelivery.marker(UUID.randomUUID());
        String message = marker + AnalysisService.analysisComment(incident, result);
        assertThat(message).startsWith(marker + "[source:database:43] 🔥")
                .contains("…\n• latency: 100 → 500 ms", "200 → 600 s")
                .endsWith("errors: 300 → 700 rpm");
        assertThat(message.length()).isBetween(1999, 2000);
        assertThat(message.codePoints().anyMatch(c -> c >= 0xD800 && c <= 0xDFFF)).isFalse();

        var api = spy(new ZabbixApi(null));
        org.mockito.Mockito.doNothing().when(api).acknowledge(eq("43"), anyInt(), anyString(), isNull());
        api.comment("43", message);
        org.mockito.Mockito.verify(api).acknowledge(eq("43"), anyInt(), eq(message), isNull());
    }

    @Test
    void zabbixHeapGrowthRemainsEvidenceWhenAdvisorCannotReconstructTheTransition() {
        var open = incident(46, "worker-7", "retained heap", START);
        var original = open.problems().getFirst();
        var measured = open.withProblems(List.of(new Problem(original.eventId(), original.triggerName(),
                original.severity(), original.hosts(), List.of(new Tag("advisor.signal", "heap_growth")), START, null)));
        incidents.createIfAbsent(measured);
        service(new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                return context(i, new TimeWindow(IncidentFixtures.WINDOW.from(), now),
                        graph, List.of("worker-7"), List.of(), List.of());
            }
        }).analyze(measured.id());
        var result = incidents.find(measured.id()).orElseThrow().analysis();
        assertThat(result.deviations()).isEmpty();
        assertThat(result.topSuspect()).isEqualTo("worker-7");
        assertThat(result.suspects().getFirst().reasons()).anyMatch(reason -> reason.contains("HEAP_GROWTH"));
    }

    @Test
    void emptyTelemetryLeavesNoSourceInApiOrComment() {
        var open = incident(45, "gateway", "gateway: доля 5xx выше 10%", START);
        incidents.createIfAbsent(open);
        service(new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                return context(i, new TimeWindow(IncidentFixtures.WINDOW.from(), now),
                        graph, List.of("gateway"), List.of(), List.of());
            }
        }).analyze(open.id());

        var api = new IncidentController(incidents, mock(FeedbackRepository.class),
                mock(AnalysisScheduler.class), Clock.fixed(START.plusSeconds(120), ZoneOffset.UTC));
        var row = api.list(1).getFirst();
        assertThat(row.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(row.topSuspect()).isNull();
        assertThat(row.summary()).startsWith("Недостаточно данных");

        var saved = incidents.find(open.id()).orElseThrow();
        var fault = IncidentFixtures.fault("replay", "empty-telemetry", "ERROR_BURST",
                "gateway", START, Duration.ofMinutes(1));
        var report = new TimeOverlapEvaluator().evaluate(List.of(fault), List.of(saved));
        assertThat(report.sourceCorrect()).isZero();
        assertThat(report.sourceInTop3()).isZero();
        assertThat(report.rows()).singleElement().satisfies(evaluated -> {
            assertThat(evaluated.predictedSource()).isNull();
            assertThat(evaluated.rankOfExpected()).isNull();
        });
        assertThat(comments).singleElement().asString()
                .contains("Недостаточно данных").doesNotContain("Вероятный источник");
    }

    @Test
    void analysisCarriesAtLeastTwoCharacteristicLogLinesOfTheSourceAndNoInfoNoise() {
        Incident incident = incident(44, "gateway", "gateway: доля 5xx выше 10%", START);
        incidents.createIfAbsent(incident);

        service(new FakeSource()).analyze(incident.id());

        var evidence = incidents.find(incident.id()).orElseThrow().analysis().logEvidence();
        assertThat(evidence).filteredOn(e -> e.host().equals("database")).hasSizeGreaterThanOrEqualTo(2)
                .allSatisfy(e -> assertThat(e.example()).contains(" ERROR ").contains("Unhandled exception"));
        assertThat(evidence).noneMatch(e -> e.example().contains(" INFO "));
        assertThat(incidents.find(incident.id()).orElseThrow().analysis().explanation().details())
                .contains("Логи:").contains("Deadlock detected");
    }

    @Test
    void resolvedIncidentUsesTheCatalogAndHistoryAtRecoveryEvenOnReanalysis() {
        var open = incident(46, "gateway", "5xx", START);
        Instant end = START.plusSeconds(30);
        incidents.createIfAbsent(open.withProblems(List.of(open.problems().getFirst().recoveredAt(end))));
        FakeSource timeline = new FakeSource() {
            @Override
            public ServiceGraphProvider.Catalog catalog(Instant asOf, boolean historical) {
                assertThat(historical).isTrue();
                assertThat(asOf).isEqualTo(end);
                return super.catalog(asOf, historical);
            }

            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                assertThat(now).isEqualTo(end);
                return super.load(i, graph, now);
            }
        };
        service(timeline).analyze(open.id());
        var first = incidents.find(open.id()).orElseThrow().analysis().graph();
        assertThat(incidents.queueAnalysis(open.id())).isTrue();
        service(timeline).analyze(open.id());
        assertThat(incidents.find(open.id()).orElseThrow().analysis().graph()).isEqualTo(first);
        assertThat(first.asOf()).isEqualTo(end);
        assertThat(first.edges()).allMatch(edge -> !edge.observedAt().isAfter(end));
    }

    @Test
    void storesSourceWithHealthSignalAndTwoAddressedClientsWithoutTargetTelemetry() {
        var open = incident(48, "ledger", "availability check", START);
        var p = open.problems().getFirst();
        var outage = open.withProblems(List.of(new Problem(p.eventId(), p.triggerName(), p.severity(), p.hosts(),
                List.of(new Tag("advisor.signal", "down")), START, null)));
        incidents.createIfAbsent(outage);

        service(new FakeSource() {
            @Override
            public List<ServiceGraphProvider.HostInfo> hosts() {
                return List.of("ledger", "frontend", "worker", "unrelated").stream()
                        .map(h -> new ServiceGraphProvider.HostInfo(h, h, List.of(), List.of())).toList();
            }

            @Override
            public ServiceGraphProvider.Input discover(ServiceGraphProvider.Catalog catalog, Instant asOf, List<String> hosts) {
                var calls = List.of("frontend", "worker").stream().map(h ->
                        new ServiceGraphProvider.Call(h, "ledger", START, h + "-log")).toList();
                return new ServiceGraphProvider.Input(asOf, catalog, calls, List.of(), List.of());
            }

            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                var window = new TimeWindow(START.minusSeconds(900), now);
                var logs = List.of("frontend", "worker").stream().map(h -> {
                    var stream = IncidentFixtures.logSeries(h, List.of(
                            new LogSeries.Line(START, "ERROR downstream ledger unreachable", null, null),
                            new LogSeries.Line(START.plusSeconds(8), "ERROR downstream ledger unreachable", null, null)));
                    return new LogSeries(stream.item(), stream.lines(),
                            List.of(new TimeWindow(window.from(), START.minusSeconds(330))));
                }).toList();
                return context(i, window, graph, List.of("ledger", "frontend", "worker"), List.of(), logs);
            }
        }).analyze(outage.id());

        var result = incidents.find(outage.id()).orElseThrow().analysis();
        assertThat(result.diagnosis()).isEqualTo(new Diagnosis(Diagnosis.Kind.SERVICE, "ledger", List.of()));
        assertThat(result.graph().edges()).hasSize(2).allMatch(e -> e.target().equals("ledger")
                && e.source() == GraphSnapshot.Source.ADDRESSED_LOG);
        assertThat(result.callObservations()).extracting(CallObservation::caller)
                .containsExactlyInAnyOrder("frontend", "worker");
        assertThat(result.suspects().getFirst().hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.NO_DATA);
        assertThat(result.explanation().details()).contains("frontend", "worker", "нет метрик и логов ledger");
    }

    @Test
    void changingFirstBurstCannotChangeSourceOrOnsetOfSecondEpisode() {
        Instant firstStart = START.minusSeconds(420), recovery = START.minusSeconds(300), repeat = START.minusSeconds(180);
        var old = incident(930, "orders", "timeout", firstStart);
        incidents.createIfAbsent(old.withProblems(List.of(old.problems().getFirst().recoveredAt(recovery))));
        var current = incident(931, "orders", "timeout", repeat);
        incidents.createIfAbsent(current);

        class Replay extends FakeSource {
            boolean includeBurst = true;
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                var window = new TimeWindow(repeat.minusSeconds(900), now);
                var lines = new ArrayList<LogSeries.Line>();
                if (includeBurst) {
                    for (int n = 0; n < 100; n++) lines.add(new LogSeries.Line(firstStart.plusSeconds(n),
                            "ERROR Timeout on request " + n, null, null));
                }
                lines.add(new LogSeries.Line(repeat.plusSeconds(5), "ERROR Timeout on request 222", null, null));
                var metrics = List.of(IncidentFixtures.sustainedChange("database", "latency", window,
                        repeat.minusSeconds(20), 10, 200));
                return context(i, window, graph, List.of("database", "orders", "gateway"), metrics,
                        List.of(IncidentFixtures.logSeries("orders", lines)));
            }
        }
        var source = new Replay();
        var analysis = service(source);
        analysis.analyze(current.id());
        var with = incidents.find(current.id()).orElseThrow().analysis();
        assertThat(with.topSuspect()).isEqualTo("database");
        assertThat(with.suspects().getFirst().firstDeviationAt()).isEqualTo(repeat.minusSeconds(20));
        assertThat(with.logEvidence()).singleElement().satisfies(l -> assertThat(l.firstSeen()).isEqualTo(repeat.plusSeconds(5)));
        assertThat(with.episode().contextOnly()).anyMatch(s -> s.incidentId().equals(old.id()) && s.observations() == 100);
        assertThat(with.episode().previous()).singleElement().satisfies(r -> assertThat(r.incidentId()).isEqualTo(old.id()));
        assertThat(with.explanation().details()).contains(old.id().toString(), "Только контекст", "timeout");
        source.includeBurst = false;
        assertThat(incidents.queueAnalysis(current.id())).isTrue();
        analysis.analyze(current.id());
        var without = incidents.find(current.id()).orElseThrow().analysis();
        assertThat(without.suspects()).isEqualTo(with.suspects());
        assertThat(without.logEvidence()).isEqualTo(with.logEvidence());
        assertThat(without.deviations()).isEqualTo(with.deviations());
    }

    @Test
    void confirmedLateOnsetReachesRankingAndLabelledEvaluation() {
        var current = incident(933, "database", "latency high", START);
        var onset = START.minus(Duration.ofHours(6));
        incidents.createIfAbsent(current);
        service(new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                var history = new TimeWindow(MetricSeries.referenceBefore(START).from(), START.minusSeconds(900));
                var window = new TimeWindow(history.to(), now);
                var early = IncidentFixtures.metricSeries("database", "latency", history, Duration.ofMinutes(1),
                        t -> t.isBefore(onset) ? 100 : 400);
                var raw = IncidentFixtures.metricSeries("database", "latency", window, Duration.ofMinutes(1), t -> 400);
                var series = new MetricSeries(raw.item(), raw.points(), List.of(), early.points(), List.of(), false);
                return context(i, window, graph, List.of("database"), List.of(series), List.of());
            }
        }).analyze(current.id());
        var saved = incidents.find(current.id()).orElseThrow();
        assertThat(saved.analysis().suspects()).singleElement().satisfies(s -> {
            assertThat(s.host()).isEqualTo("database");
            assertThat(s.firstDeviationAt()).isEqualTo(onset);
        });
        var label = IncidentFixtures.fault("109", "late", "LATENCY", "database", onset, Duration.ofHours(7));
        var score = new TimeOverlapEvaluator().evaluate(List.of(label), List.of(saved));
        assertThat(score.sourceCorrect()).isOne();
        assertThat(score.sourceInTop3()).isOne();
    }

    @Test
    void coldMetricKeepsReasonInSavedResultAndDoesNotNameTheTriggerHostAsSource() {
        var current = incident(932, "database", "latency", START);
        incidents.createIfAbsent(current);
        service(new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                var window = new TimeWindow(START.minusSeconds(900), now);
                var series = IncidentFixtures.metricSeries("database", "latency", new TimeWindow(START, now),
                        Duration.ofSeconds(10), t -> 400);
                return context(i, window, graph, List.of("database"), List.of(series), List.of());
            }
        }).analyze(current.id());
        var result = incidents.find(current.id()).orElseThrow().analysis();
        var report = result.episode().metricAssessments().getFirst();
        assertThat(report.status()).isEqualTo(MetricAssessment.Status.INSUFFICIENT_DATA);
        assertThat(result.explanation().details()).contains(report.reason());
        assertThat(result.explanation().summary()).contains("Источник не определён");
        assertThat(result.topSuspect()).isNull();
        assertThat(result.suspects()).isEmpty();
        assertThat(result.deviations()).isEmpty();
        var label = IncidentFixtures.fault("109", "cold", "LATENCY", "database", START, Duration.ofHours(1));
        var score = new TimeOverlapEvaluator().evaluate(List.of(label), incidents.findAll());
        assertThat(score.faults()).isOne();
        assertThat(score.sourceCorrect()).isZero();
        assertThat(score.sourceInTop3()).isZero();
    }

    @Test
    void failureIsStoredAndDoesNotThrow() {
        Incident incident = incident(43, "gateway", "x", START);
        incidents.createIfAbsent(incident);

        service(new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph g, Instant now) {
                throw new IllegalStateException("Zabbix недоступен");
            }
        }).analyze(incident.id());

        Incident failed = incidents.find(incident.id()).orElseThrow();
        assertThat(metrics.snapshot().errors()).isOne();
        assertThat(metrics.snapshot().analyses()).isZero();
        assertThat(failed.analysisStatus()).isEqualTo(AnalysisStatus.FAILED);
        assertThat(failed.analysisError()).contains("Zabbix недоступен");
        assertThat(comments).isEmpty();
    }

    @Test
    void analyzedAtIncludesContextLoadingAndExplanationButNotPublication() {
        Incident incident = incident(45, "gateway", "x", START);
        incidents.createIfAbsent(incident);
        Instant contextTime = START.plusSeconds(120);
        AtomicReference<Instant> time = new AtomicReference<>(contextTime);
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> time.get());
        AtomicReference<Instant> receivedContextTime = new AtomicReference<>();
        AtomicReference<Instant> savedCompletion = new AtomicReference<>();
        doAnswer(invocation -> {
            ru.itmo.advisor.domain.model.AnalysisResult result = invocation.getArgument(1);
            savedCompletion.set(result.completedAt());
            time.updateAndGet(t -> t.plusSeconds(7));
            return invocation.callRealMethod();
        }).when(incidents).saveAnalysis(eq(incident.id()), any(), any());
        ContextSource source = new FakeSource() {
            @Override
            public IncidentContext load(Incident i, ServiceGraph graph, Instant now) {
                receivedContextTime.set(now);
                time.updateAndGet(t -> t.plusSeconds(10));
                return super.load(i, graph, now);
            }
        };
        ExplanationWriter delegate = new TemplateExplanationWriter(new StubLlmClient());
        ExplanationWriter explanationWriter = (context, suspects, deviations, logs) -> {
            var explanation = delegate.write(context, suspects, deviations, logs);
            time.updateAndGet(t -> t.plusSeconds(20));
            return explanation;
        };

        var service = service(source, clock, explanationWriter, () -> time.updateAndGet(t -> t.plusSeconds(30)));
        service.analyze(incident.id());

        var analyzed = incidents.find(incident.id()).orElseThrow();
        assertThat(analyzed.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(receivedContextTime.get()).isEqualTo(contextTime);
        assertThat(analyzed.analysis().analyzedAt()).isEqualTo(contextTime.plusSeconds(30));
        assertThat(analyzed.analysis().completedAt()).isEqualTo(contextTime.plusSeconds(30));
        assertThat(savedCompletion.get()).isEqualTo(contextTime.plusSeconds(30));
        assertThat(Duration.between(contextTime, analyzed.analysis().completedAt())).isEqualTo(Duration.ofSeconds(30));
        var fault = IncidentFixtures.fault("scenario", "fault", "LATENCY", "database", START, Duration.ofMinutes(5));
        var report = new TimeOverlapEvaluator().evaluate(List.of(fault), List.of(analyzed));
        assertThat(report.matched()).isEqualTo(1);
        assertThat(report.timeToAnswerObservations()).isEqualTo(1);
        assertThat(report.meanTimeToAnswer()).isEqualTo(Duration.ofSeconds(150));
        assertThat(report.rows().getFirst().timeToAnswer()).isEqualTo(Duration.ofSeconds(150));
        assertThat(comments).hasSize(1);
        assertThat(time.get()).isEqualTo(contextTime.plusSeconds(67));
        assertThat(analyzed.analysis().firstCompletedAt()).isEqualTo(contextTime.plusSeconds(30));
        assertThat(analyzed.analysis().algorithmVersion()).isNotBlank();

        assertThat(incidents.queueAnalysis(incident.id())).isTrue();
        service.analyze(incident.id());
        var reanalyzed = incidents.find(incident.id()).orElseThrow();
        assertThat(reanalyzed.analysis().completedAt()).isAfter(analyzed.analysis().completedAt());
        assertThat(reanalyzed.analysis().firstCompletedAt()).isEqualTo(analyzed.analysis().firstCompletedAt());
        assertThat(new TimeOverlapEvaluator().evaluate(List.of(fault), List.of(reanalyzed)).meanTimeToAnswer())
                .isEqualTo(Duration.ofSeconds(150));
    }

    private AnalysisService service(ContextSource source) {
        return service(source, Clock.fixed(START.plusSeconds(120), ZoneOffset.UTC),
                new TemplateExplanationWriter(new StubLlmClient()), () -> { });
    }

    private AnalysisService service(ContextSource source, Clock clock, ExplanationWriter explanationWriter,
                                    Runnable onComment) {
        ZabbixWriter writer = new ZabbixWriter() {
            public void push(String host, String key, Object value) { }

            public void comment(long eventId, String message) {
                comments.add(message);
                onComment.run();
            }

            public void markSymptom(long eventId, long causeEventId) { }

            public String createTrigger(String d, String e, int p, String c) {
                return "1";
            }

            public void updateTrigger(String id, Map<String, Object> f) { }
        };
        return new AnalysisService(incidents, source, new TagServiceGraphProvider(), new RobustDeviationDetector(),
                new PatternLogEvidenceExtractor(), new GraphEvidenceRanker(), explanationWriter,
                new NoCauseSymptomPolicy(), writer, new AdvisorProperties(null, null, null, null, null, null), clock,
                immediateDelivery(incidents, writer), metrics);
    }

    static AnalysisCommentDelivery immediateDelivery(InMemoryIncidentRepository incidents, ZabbixWriter writer) {
        AnalysisCommentDelivery delivery = mock(AnalysisCommentDelivery.class);
        doAnswer(call -> {
            UUID id = call.getArgument(0);
            Incident incident = incidents.find(id).orElseThrow();
            if (incident.analysis().explanation() != null) {
                incident.problemEventIds().forEach(eventId -> writer.comment(eventId,
                        AnalysisService.COMMENT_PREFIX + incident.analysis().explanation().summary()));
            }
            return null;
        }).when(delivery).deliver(org.mockito.ArgumentMatchers.any());
        return delivery;
    }

    /** gateway → orders → database; задержка database выросла раньше, чем ошибки у остальных. */
    static class FakeSource implements ContextSource {

        @Override
        public ServiceGraphProvider.Catalog catalog(Instant asOf, boolean historical) {
            return new ServiceGraphProvider.Catalog(asOf, hosts());
        }

        @Override
        public ServiceGraphProvider.Input discover(ServiceGraphProvider.Catalog catalog, Instant asOf, List<String> hosts) {
            return new ServiceGraphProvider.Input(asOf, catalog, List.of(), List.of(), List.of());
        }

        public List<ServiceGraphProvider.HostInfo> hosts() {
            return CascadeFixture.HOSTS;
        }

        @Override
        public IncidentContext load(Incident incident, ServiceGraph graph, Instant now) {
            var scope = new LinkedHashSet<String>();
            incident.hostNames().forEach(host -> scope.addAll(graph.neighbourhood(host, 2)));
            var window = new TimeWindow(IncidentFixtures.WINDOW.from(), now);
            return context(incident, window, graph, List.copyOf(scope),
                    metrics(window).stream().filter(series -> scope.contains(series.item().host())).toList(),
                    CascadeFixture.logs(window).stream().filter(series -> scope.contains(series.item().host())).toList());
        }

        List<MetricSeries> metrics(TimeWindow window) {
            return CascadeFixture.metrics(window);
        }
    }
}
