package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.host;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.sustainedChange;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.explain.TemplateExplanationWriter;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.BaselineDeviationDetector;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.EarliestDeviationRanker;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.analysis.ranking.GraphWindowMergePolicy;
import ru.itmo.advisor.analysis.ranking.NoCauseSymptomPolicy;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.ExpectedEventRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.model.ZabbixEvent;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.llm.StubLlmClient;
import ru.itmo.advisor.zabbix.ZabbixApi;

/**
 * Проблемы из коннектора → инциденты на карте стенда test-server:
 * gateway → orders → payments → database, orders → database.
 * События повторяют то, что Zabbix присылает на плейбуках cascade-database и two-incidents.
 */
class IncidentServiceTest {

    private static final Instant T0 = START;

    private final InMemoryIncidentRepository incidents = new InMemoryIncidentRepository();
    private final ExpectedEventRepository expected = org.mockito.Mockito.mock(ExpectedEventRepository.class);
    private final Map<Long, List<String>> comments = new LinkedHashMap<>();
    private final List<UUID> scheduled = new ArrayList<>();
    private final List<AnalysisScheduler> schedulers = new ArrayList<>();

    @AfterEach
    void stopSchedulers() {
        schedulers.forEach(AnalysisScheduler::destroy);
    }

    @Test
    void cascadeDatabasePlaybookGivesOneIncidentAndOneAnalysis() {
        IncidentService service = service(Duration.ofSeconds(60));

        service.onEvents(List.of(
                problem(101, "database", "database: задержка выше 1 с", 20),
                problem(102, "orders", "orders: доля 5xx выше 10%", 28)));
        service.onEvents(List.of(
                problem(103, "payments", "payments: задержка выше 1 с", 30),
                problem(104, "gateway", "gateway: доля 5xx выше 10%", 33),
                problem(105, "orders", "orders: задержка выше 1 с", 41)));

        assertThat(incidents.findAll()).singleElement().satisfies(i -> {
            assertThat(i.problemEventIds()).containsExactly(101L, 102L, 103L, 104L, 105L);
            assertThat(i.problemEventId()).isEqualTo(101);
            assertThat(i.hostNames()).containsExactlyInAnyOrder("database", "orders", "payments", "gateway");
        });
        assertThat(scheduled).hasSize(1);
    }

    @Test
    void lateRecoverySeparatesParaphrasesThatDidNotActuallyOverlap() {
        var service = service(Duration.ofSeconds(60));
        var first = problem(181, "gateway", "gateway: сервис недоступен", 0);
        var second = problem(182, "gateway", "gateway: нет ответа больше минуты", 10);
        service.onEvents(List.of(first, second));
        service.onEvents(List.of(second));
        var group = incidents.findByEventId(181).orElseThrow();
        assertThat(group.problemEventIds()).containsExactly(181L, 182L);
        assertThat(scheduled).containsExactly(group.id());

        service.onEvents(List.of(recovery(181, 10)));
        var closed = incidents.find(group.id()).orElseThrow();
        assertThat(closed.problemEventIds()).containsExactly(181L);
        assertThat(closed.status()).isEqualTo(IncidentStatus.RESOLVED);
        var next = incidents.findByEventId(182).orElseThrow();
        assertThat(next.id()).isNotEqualTo(group.id());
        assertThat(next.status()).isEqualTo(IncidentStatus.OPEN);
    }

    @Test
    void twoIncidentsPlaybookGivesTwoIncidents() {
        IncidentService service = service(Duration.ofSeconds(60));

        // 5xx на database в 60 с — каскад; утечка памяти на gateway в 120 с — независимый сбой
        service.onEvents(List.of(
                problem(201, "database", "database: доля 5xx выше 10%", 80),
                problem(202, "orders", "orders: доля 5xx выше 10%", 85),
                problem(203, "gateway", "gateway: доля 5xx выше 10%", 90),
                problem(204, "gateway", "gateway: память выше 90%", 160)));

        List<Incident> all = incidents.findAll();
        assertThat(all).hasSize(2);
        assertThat(all.get(0).problemEventIds()).containsExactly(201L, 202L, 203L);
        assertThat(all.get(1).problemEventIds()).containsExactly(204L);
        assertThat(scheduled).hasSize(2);
    }

    @Test
    void overlappingFaultsInIndependentBranchesAreAnalyzedSeparately() {
        ContextSource source = new StandSource() {
            @Override
            public List<ServiceGraphProvider.HostInfo> hosts() {
                var hosts = new ArrayList<>(super.hosts());
                hosts.add(host("billing", "ledger"));
                hosts.add(host("ledger"));
                return hosts;
            }

            @Override
            List<MetricSeries> metrics(TimeWindow window) {
                var metrics = new ArrayList<>(super.metrics(window));
                metrics.add(sustainedChange("ledger", "Задержка", window, T0.minusSeconds(30), 50, 400));
                return metrics;
            }
        };
        AnalysisService analysis = analysis(source);
        IncidentService service = service(Duration.ofSeconds(60), source, analysis);

        service.onEvents(List.of(problem(211, "gateway", "gateway: доля 5xx", 0),
                problem(212, "billing", "billing: таймаут", 5),
                problem(213, "orders", "orders: доля 5xx", 10)));

        assertThat(scheduled).hasSize(2).doesNotHaveDuplicates();
        scheduled.forEach(analysis::analyze);

        assertThat(incidents.findAll()).extracting(Incident::problemEventIds, Incident::analysisStatus,
                        i -> i.analysis().topSuspect())
                .containsExactlyInAnyOrder(tuple(List.of(211L, 213L), AnalysisStatus.DONE, "database"),
                        tuple(List.of(212L), AnalysisStatus.DONE, "ledger"));
    }

    @Test
    void firstAnswersForTwoChainsIdentifyBothSourcesAcrossBatchesAndRecovery() {
        var source = new StandSource() {
            public List<ServiceGraphProvider.HostInfo> hosts() {
                return List.of(host("edge", "worker"), host("worker"), host("api", "store"), host("store"));
            }

            List<MetricSeries> metrics(TimeWindow window) {
                return List.of(sustainedChange("store", "Server errors", window, T0, 1, 50),
                        sustainedChange("worker", "Client errors", window, T0, 1, 50));
            }
        };
        var analysis = new AnalysisService(incidents, source, new TagServiceGraphProvider(),
                new RobustDeviationDetector(), new PatternLogEvidenceExtractor(), new GraphEvidenceRanker(),
                new TemplateExplanationWriter(new StubLlmClient()), new NoCauseSymptomPolicy(),
                org.mockito.Mockito.mock(ZabbixWriter.class), props(), Clock.fixed(T0.plusSeconds(60), ZoneOffset.UTC),
                org.mockito.Mockito.mock(AnalysisCommentDelivery.class), org.mockito.Mockito.mock(AdvisorMetrics.class));
        var service = service(Duration.ofSeconds(60), source, analysis);
        service.onEvents(List.of(problem(221, "worker", "worker: аномальное сочетание метрик", 4),
                problem(222, "edge", "edge: аномальное сочетание метрик", 4),
                problem(223, "store", "store: доля 5xx выше 10%", 6)));
        service.onEvents(List.of(problem(224, "api", "api: новые типы ошибок в логах", 8),
                problem(225, "api", "api: доля 5xx выше 10%", 10),
                problem(226, "edge", "edge: доля 5xx выше 10%", 13),
                problem(227, "worker", "worker: доля 4xx выше 20%", 14)));
        assertThat(scheduled).hasSize(2).doesNotHaveDuplicates();
        scheduled.forEach(analysis::analyze);
        assertThat(incidents.findAll()).extracting(Incident::problemEventIds, i -> i.analysis().topSuspect())
                .containsExactlyInAnyOrder(tuple(List.of(221L, 222L, 226L, 227L), "worker"),
                        tuple(List.of(223L, 224L, 225L), "store"));
        for (long id = 221; id <= 227; id++) service.onEvents(List.of(recovery(id, 80)));
        assertThat(incidents.findAll()).hasSize(2).allMatch(i -> i.status() == IncidentStatus.RESOLVED);
    }

    @Test
    void mergeWindowIsTakenFromSettings() {
        IncidentService wide = service(Duration.ofMinutes(5));
        wide.onEvents(List.of(problem(301, "database", "db", 0), problem(302, "gateway", "gw", 200)));
        assertThat(incidents.findAll()).hasSize(1);

        incidents.byId.clear();
        IncidentService off = service(Duration.ZERO);
        off.onEvents(List.of(problem(311, "database", "db", 0), problem(312, "database", "db 2", 1)));
        assertThat(incidents.findAll()).hasSize(2);
    }

    @Test
    void recoverySplitsEvenBriefFlappingAndDuplicatesDoNotChangeTheVersion() {
        var service = service(Duration.ofSeconds(60));
        var start = problem(901, "orders", "timeout", -35);
        var ok = recovery(901, -20);
        var next = problem(902, "orders", "timeout", -19);
        service.onEvents(List.of(next, start, ok));
        var old = incidents.findByEventId(901).orElseThrow();
        var second = incidents.findByEventId(902).orElseThrow();
        assertThat(second.id()).isNotEqualTo(old.id());
        service.onEvents(List.of(ok, next, start));
        assertThat(incidents.findByEventId(901)).contains(old);
        assertThat(incidents.findByEventId(902)).contains(second);
        analysis().analyze(second.id());
        assertThat(incidents.find(second.id()).orElseThrow().analysis().episode().previous())
                .singleElement().satisfies(r -> {
                    assertThat(r.kind()).isEqualTo("POSSIBLE_FLAPPING");
                    assertThat(r.incidentId()).isEqualTo(old.id());
                });
    }

    @Test
    void lateRecoverySeparatesTwoObservationsPreviouslyContinuousAcrossTelemetryGap() {
        var service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(910, "database", "pool exhausted", -420)));
        var id = incidents.findByEventId(910).orElseThrow().id();
        service.onEvents(List.of(problem(911, "database", "pool exhausted", -180)));
        assertThat(incidents.find(id).orElseThrow().problemEventIds()).containsExactly(910L, 911L);
        analysis().analyze(id);
        service.onEvents(List.of(recovery(910, -300)));
        var first = incidents.find(id).orElseThrow();
        var next = incidents.findByEventId(911).orElseThrow();
        assertThat(next.id()).isNotEqualTo(id);
        assertThat(first.problemEventIds()).containsExactly(910L);
        assertThat(first.resolvedAt()).isEqualTo(T0.minusSeconds(300));
        assertThat(first.revision()).isGreaterThan(first.analysis().episode().revision());
        analysis().analyze(next.id());
        assertThat(incidents.find(next.id()).orElseThrow().analysis().episode().previous())
                .singleElement().satisfies(r -> assertThat(r.kind()).isEqualTo("POSSIBLE_REPEAT"));
    }

    @Test
    void recoveryDeliveredBeforeProblemSurvivesServiceRecreationAndLateProblemUsesEventTime() {
        service(Duration.ofSeconds(60)).onEvents(List.of(recovery(921, -300)));
        var service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(921, "database", "latency", -420),
                problem(922, "database", "latency", -180)));
        var first = incidents.findByEventId(921).orElseThrow();
        var second = incidents.findByEventId(922).orElseThrow();
        service.onEvents(List.of(recovery(923, -380), problem(923, "orders", "timeout", -410)));
        assertThat(incidents.findByEventId(923).orElseThrow().id()).isEqualTo(first.id());
        assertThat(incidents.find(first.id()).orElseThrow().resolvedAt()).isEqualTo(T0.minusSeconds(300));
        assertThat(incidents.find(second.id()).orElseThrow().problemEventIds()).containsExactly(922L);
        assertThat(incidents.pendingRecovery(921)).isEmpty();
    }

    @Test
    void lateEarlierEpisodeRefreshesTheNextPublishedRepeatEvenOutsideLookback() {
        var service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(940, "database", "timeout", 0)));
        var current = incidents.findByEventId(940).orElseThrow();
        analysis().analyze(current.id());
        assertThat(incidents.find(current.id()).orElseThrow().analysis().episode().previous()).isEmpty();
        service.onEvents(List.of(problem(939, "database", "timeout", -3600), recovery(939, -3540)));
        var earlier = incidents.findByEventId(939).orElseThrow();
        var pending = incidents.find(current.id()).orElseThrow();
        assertThat(pending.analysisStatus()).isEqualTo(AnalysisStatus.PENDING);
        assertThat(pending.revision()).isGreaterThan(pending.analysis().episode().revision());
        analysis().analyze(current.id());
        assertThat(incidents.find(current.id()).orElseThrow().analysis().episode().previous())
                .singleElement().satisfies(r -> assertThat(r.href()).isEqualTo("/api/incidents/" + earlier.id()));
    }

    @Test
    void repeatedDeliveryDoesNotDuplicateProblem() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(401, "database", "db", 0), problem(402, "orders", "orders", 5)));
        service.onEvents(List.of(problem(402, "orders", "orders", 5)));

        assertThat(incidents.findAll()).singleElement()
                .satisfies(i -> assertThat(i.problemEventIds()).containsExactly(401L, 402L));
    }

    @Test
    void incidentIsResolvedWhenAllItsProblemsAre() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(501, "database", "db", 0), problem(502, "orders", "orders", 5)));

        service.onEvents(List.of(recovery(501, 100)));
        assertThat(incidents.findAll()).singleElement().satisfies(i -> {
            assertThat(i.status()).isEqualTo(IncidentStatus.OPEN);
            assertThat(i.resolvedAt()).isNull();
        });

        service.onEvents(List.of(recovery(502, 130)));
        assertThat(incidents.findAll()).singleElement().satisfies(i -> {
            assertThat(i.status()).isEqualTo(IncidentStatus.RESOLVED);
            assertThat(i.resolvedAt()).isEqualTo(T0.plusSeconds(130));
        });
    }

    @Test
    void problemAfterRecoveryCreatesNewIncidentNotMergedIntoResolvedOne() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(901, "database", "database: задержка", 0)));
        service.onEvents(List.of(recovery(901, 50)));

        // Новый сбой после восстановления — отдельный ID, даже в пределах окна объединения.
        service.onEvents(List.of(problem(902, "database", "database: задержка снова", 55)));

        assertThat(incidents.findAll()).hasSize(2);
        assertThat(incidents.findAll()).extracting(Incident::status)
                .containsExactlyInAnyOrder(IncidentStatus.RESOLVED, IncidentStatus.OPEN);
        assertThat(incidents.findByEventId(902)).isPresent();
    }

    @Test
    void analysisRunsOnceAndCommentsEveryProblem() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(601, "gateway", "gateway: доля 5xx", 0),
                problem(602, "orders", "orders: доля 5xx", 3)));
        UUID id = incidents.findAll().get(0).id();

        analysis().analyze(id);

        assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(comments).containsOnlyKeys(601L, 602L);
        assertThat(comments.values()).allSatisfy(c -> assertThat(c).singleElement().asString()
                .startsWith(AnalysisService.COMMENT_PREFIX).contains("database"));
    }

    @Test
    void lateProblemCreatesANewAnalysisVersionForTheJoinedEvent() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(701, "gateway", "gateway: доля 5xx", 0)));
        UUID id = incidents.findAll().get(0).id();
        analysis().analyze(id);

        service.onEvents(List.of(problem(702, "database", "database: задержка", 40)));

        assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.PENDING);
        assertThat(comments).doesNotContainKey(702L);
        analysis().analyze(id);
        assertThat(incidents.find(id).orElseThrow().problemEventIds()).containsExactly(701L, 702L);
        assertThat(comments).containsOnlyKeys(701L, 702L);
        assertThat(comments.get(702L)).singleElement().asString().contains("Версия 2");
        assertThat(incidents.find(id).orElseThrow().analysis().episode().problemEventIds()).containsExactly(701L, 702L);
        assertThat(scheduled).containsExactly(id, id);
    }

    @Test
    void catchUpCreatesIncidentForProblemTheConnectorNeverDelivered() {
        FakeZabbix zabbix = new FakeZabbix();
        zabbix.open(801, "database", "database: задержка выше 1 с", 0);

        catchUp(zabbix);

        assertThat(incidents.findByEventId(801)).isPresent();
        assertThat(incidents.findOpen()).hasSize(1);
        assertThat(scheduled).hasSize(1);
    }

    @Test
    void repeatedCatchUpAndLateConnectorDeliveryDoNotDuplicate() {
        FakeZabbix zabbix = new FakeZabbix();
        zabbix.open(811, "database", "database: задержка выше 1 с", 0);

        IncidentService service = catchUp(zabbix);
        catchUp(zabbix, service);
        service.onEvents(List.of(problem(811, "database", "database: задержка выше 1 с", 0)));

        assertThat(incidents.findAll()).hasSize(1);
        assertThat(scheduled).hasSize(1);
    }

    @Test
    void catchUpResolvesProblemWhoseRecoveryWasMissedEvenWhenProblemGetNoLongerListsIt() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(821, "database", "db", 0)));
        FakeZabbix zabbix = new FakeZabbix(); // problem.get пуст: проблема давно закрыта
        zabbix.closed(821, "database", "db", 0, 90);

        catchUp(zabbix, service);

        Incident incident = incidents.findByEventId(821).orElseThrow();
        assertThat(incident.status()).isEqualTo(IncidentStatus.RESOLVED);
        assertThat(incident.resolvedAt()).isEqualTo(T0.plusSeconds(90));
    }

    @Test
    void catchUpCreatesAndClosesRecentlyClosedProblemMissedCompletely() {
        FakeZabbix zabbix = new FakeZabbix();
        zabbix.closed(831, "gateway", "gateway: доля 5xx", 0, 40);
        zabbix.listedAsRecent(831);

        catchUp(zabbix);

        assertThat(incidents.findByEventId(831).orElseThrow().status()).isEqualTo(IncidentStatus.RESOLVED);
    }

    @Test
    void catchUpKeepsOpenIncidentOpenWhileZabbixStillHasTheProblem() {
        IncidentService service = service(Duration.ofSeconds(60));
        service.onEvents(List.of(problem(841, "database", "db", 0)));
        FakeZabbix zabbix = new FakeZabbix();
        zabbix.open(841, "database", "db", 0);

        catchUp(zabbix, service);

        assertThat(incidents.findByEventId(841).orElseThrow().status()).isEqualTo(IncidentStatus.OPEN);
    }

    private IncidentService catchUp(FakeZabbix zabbix) {
        IncidentService service = service(Duration.ofSeconds(60));
        catchUp(zabbix, service);
        return service;
    }

    private void catchUp(FakeZabbix zabbix, IncidentService service) {
        new CatchUpService(zabbix, service, incidents, props(), expected).catchUp();
    }

    /** Zabbix с заранее заданными проблемами; {@code r_eventid} события проблемы = id проблемы + 10 000. */
    private static class FakeZabbix extends ZabbixApi {
        private final Map<String, ru.itmo.advisor.zabbix.model.Event> events = new LinkedHashMap<>();
        private final List<ru.itmo.advisor.zabbix.model.Problem> listed = new ArrayList<>();

        FakeZabbix() {
            super(null);
        }

        void open(long id, String host, String name, int atSeconds) {
            events.put(String.valueOf(id), event(id, host, name, atSeconds, 1, "0"));
            listed.add(listing(id, name, atSeconds, "0"));
        }

        /** Закрыта, в problem.get её нет — только в event.get. */
        void closed(long id, String host, String name, int atSeconds, int closedAtSeconds) {
            events.put(String.valueOf(id), event(id, host, name, atSeconds, 1, String.valueOf(id + 10_000)));
            events.put(String.valueOf(id + 10_000), event(id + 10_000, host, name, closedAtSeconds, 0, "0"));
        }

        void listedAsRecent(long id) {
            var e = events.get(String.valueOf(id));
            listed.add(listing(id, e.name(), (int) (e.clock() - T0.getEpochSecond()), e.recoveryEventId()));
        }

        @Override
        public List<ru.itmo.advisor.zabbix.model.Problem> problems(boolean recent) {
            return listed;
        }

        @Override
        public List<ru.itmo.advisor.zabbix.model.Event> events(java.util.Collection<String> ids) {
            return ids.stream().map(events::get).filter(java.util.Objects::nonNull).toList();
        }

        private static ru.itmo.advisor.zabbix.model.Event event(long id, String host, String name, int atSeconds,
                                                                 int value, String recoveryId) {
            return new ru.itmo.advisor.zabbix.model.Event(String.valueOf(id), 0, 0, "1",
                    T0.plusSeconds(atSeconds).getEpochSecond(), 0, value, name, 3, recoveryId, "0",
                    List.of(new ru.itmo.advisor.zabbix.model.HostRef("1", host, host)),
                    List.of(new ru.itmo.advisor.zabbix.model.Tag("service", host)), List.of());
        }

        private static ru.itmo.advisor.zabbix.model.Problem listing(long id, String name, int atSeconds,
                                                                      String recoveryId) {
            return new ru.itmo.advisor.zabbix.model.Problem(String.valueOf(id), "1",
                    T0.plusSeconds(atSeconds).getEpochSecond(), 0, name, 3, recoveryId, "0", 0, List.of());
        }
    }

    private IncidentService service(Duration mergeWindow) {
        ContextSource source = new StandSource();
        return service(mergeWindow, source, analysis(source));
    }

    private IncidentService service(Duration mergeWindow, ContextSource source, AnalysisService analysis) {
        AnalysisScheduler scheduler = new AnalysisScheduler(analysis, incidents,
                org.mockito.Mockito.mock(ru.itmo.advisor.app.storage.AnalysisLocks.class), props()) {
            @Override
            public void scheduleDefault(UUID incidentId) {
                scheduled.add(incidentId);
            }
        };
        schedulers.add(scheduler);
        return new IncidentService(incidents, scheduler, new GraphWindowMergePolicy(mergeWindow),
                new ServiceGraphCache(new TagServiceGraphProvider(), source,
                        Clock.fixed(T0, ZoneOffset.UTC)), props(), expected);
    }

    private AnalysisService analysis() {
        return analysis(new StandSource());
    }

    private AnalysisService analysis(ContextSource source) {
        ZabbixWriter writer = new ZabbixWriter() {
            public void push(String host, String key, Object value) { }

            public void comment(long eventId, String message) {
                comments.computeIfAbsent(eventId, e -> new ArrayList<>()).add(message);
            }

            public void markSymptom(long eventId, long causeEventId) { }

            public String createTrigger(String d, String e, int p, String c) {
                return "1";
            }

            public void updateTrigger(String id, Map<String, Object> f) { }
        };
        return new AnalysisService(incidents, source, new TagServiceGraphProvider(),
                new BaselineDeviationDetector(), new PatternLogEvidenceExtractor(), new EarliestDeviationRanker(),
                new TemplateExplanationWriter(new StubLlmClient()), new NoCauseSymptomPolicy(), writer, props(),
                Clock.fixed(T0.plusSeconds(120), ZoneOffset.UTC), AnalysisServiceTest.immediateDelivery(incidents, writer),
                org.mockito.Mockito.mock(AdvisorMetrics.class));
    }

    private static AdvisorProperties props() {
        return new AdvisorProperties(null, null, null, null, null, null);
    }

    /** Карта стенда и данные каскада из {@link AnalysisServiceTest}. */
    static class StandSource extends AnalysisServiceTest.FakeSource {
        @Override
        public List<ServiceGraphProvider.HostInfo> hosts() {
            return List.of(
                    host("gateway", "orders"),
                    host("orders", "payments", "database"),
                    host("payments", "database"),
                    host("database"));
        }
    }

    private static ZabbixEvent problem(long eventId, String host, String name, int atSeconds) {
        Instant t = T0.plusSeconds(atSeconds);
        return new ZabbixEvent(t.getEpochSecond(), 0, 1, eventId, null, name, 3, List.of(new HostRef(host, host)),
                List.of("test-server"), List.of(new Tag("service", host)));
    }

    private static ZabbixEvent recovery(long problemEventId, int atSeconds) {
        Instant t = T0.plusSeconds(atSeconds);
        return new ZabbixEvent(t.getEpochSecond(), 0, 0, problemEventId + 10_000, problemEventId, null, null,
                null, null, null);
    }
}
