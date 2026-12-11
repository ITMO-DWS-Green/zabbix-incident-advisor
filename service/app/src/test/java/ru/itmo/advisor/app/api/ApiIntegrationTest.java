package ru.itmo.advisor.app.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.stream.LogSignatureStore;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.incident.AnalysisScheduler;
import ru.itmo.advisor.app.incident.AnalysisService;
import ru.itmo.advisor.app.storage.AnalysisLocks;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.app.storage.LabelRepository;
import ru.itmo.advisor.app.storage.RetentionCleanup;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.EpisodeAnalysis;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.model.FaultLabel;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Input;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.ProblemPeriod;

/** Сквозь HTTP и настоящую PostgreSQL: коннектор → инцидент → API интерфейса. Zabbix не нужен. */
@SpringBootTest(properties = {
    "advisor.analysis.delay=1h",          // разбор в тесте не запускаем — для него нужен Zabbix
    "advisor.zabbix.token=test",
    "advisor.security.ui-token=ui",
    "advisor.security.connector-token=conn",
    "ADVISOR_RETENTION_ADMIN_TOKEN=admin-settings",
    "ADVISOR_RETENTION_INCIDENTS=60d",
    "ADVISOR_RETENTION_LLM_AUDIT=14d",
})
@AutoConfigureMockMvc
@Testcontainers
class ApiIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    MockMvc mvc;

    @Autowired
    ObjectMapper json;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    RetentionCleanup retentionCleanup;

    @Autowired
    LabelRepository labels;

    @Autowired
    GraphCatalogRepository catalogs;

    @Autowired
    IncidentRepository incidents;

    @Autowired
    AnalysisService analysis;

    @Autowired
    AnalysisScheduler scheduler;

    @Autowired
    AnalysisLocks locks;

    @Autowired
    AdvisorProperties properties;

    @MockitoBean
    ZabbixApi zabbix;

    @Autowired
    FeedbackRepository feedback;

    @Test
    @Transactional
    void reviewUsesDisplayedVersionAndWeeklyReportCountsEachReviewedVersionOnce() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, status, analysis_status, analysis)
                VALUES (:id, 21001, 'timeout', 3, '2026-02-20', 'OPEN', 'DONE', '{
                    "analyzedAt":"2026-02-20T13:00:00Z","scope":["orders","db"],"suspects":[{"host":"orders"}],
                    "deviations":[{"host":"orders","metric":"latency","score":5},{"host":"db","metric":"queue","score":8}]
                }')""").param("id", id).update();
        String path = "/api/incidents/" + id + "/feedback";
        mvc.perform(post(path).header("X-Advisor-Token", "ui").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("verdict", "WRONG", "actualSource", "elsewhere"))))
                .andExpect(status().isBadRequest());
        mvc.perform(post(path).header("X-Advisor-Token", "ui").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("verdict", "CORRECT", "analyzedAt", "2026-02-19T13:00:00Z"))))
                .andExpect(status().isConflict());
        mvc.perform(post(path).header("X-Advisor-Token", "ui").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("verdict", "CORRECT")))).andExpect(status().isCreated());
        mvc.perform(post(path).header("X-Advisor-Token", "ui").header("X-Advisor-User", "engineer")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                                "verdict", "WRONG", "actualSource", "db", "analyzedAt", "2026-02-20T13:00:00Z"))))
                .andExpect(status().isCreated());
        assertThat(feedback.findByIncident(id).getLast().actualSource()).isEqualTo("db");
        jdbc.sql("""
                UPDATE feedback SET created_at = CASE WHEN verdict = 'CORRECT' THEN timestamptz '2026-03-01 23:59Z'
                                                      ELSE timestamptz '2026-03-02 00:00Z' END WHERE incident_id = :id""")
                .param("id", id).update();
        // Legacy review with no known version counts in the weekly report, but cannot calibrate signals.
        jdbc.sql("INSERT INTO feedback (incident_id, verdict, created_at) VALUES (:id, 'CORRECT', '2026-03-02 00:01Z')")
                .param("id", id).update();
        mvc.perform(get("/api/evaluation/feedback/weekly").header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].week").value("2026-03-02"))
                .andExpect(jsonPath("$[0].correct").value(1)).andExpect(jsonPath("$[0].total").value(2));
        jdbc.sql("UPDATE incident SET analysis = NULL, analysis_status = 'PENDING' WHERE id = :id").param("id", id).update();
        var signals = List.of("metric:latency", "metric:queue");
        Instant week = Instant.parse("2026-03-02T00:00:00Z");
        assertThat(feedback.votesBefore(id, week.plusSeconds(60), signals)).isEmpty();
        var old = feedback.votesBefore(UUID.randomUUID(), week, signals);
        assertThat(old.get("metric:latency").confirmed()).isEqualTo(1);
        var newer = feedback.votesBefore(UUID.randomUUID(), week.plusSeconds(60), signals);
        assertThat(newer.get("metric:latency").rejected()).isEqualTo(1);
        assertThat(newer.get("metric:queue").confirmed()).isEqualTo(1);
    }

    @Test
    void replayAndLateDeliveryKeepTheOriginalFiveMinuteWindow(@Autowired LogSignatureStore signatures) throws Exception {
        Instant start = Instant.parse("2025-01-01T00:00:00Z");
        String logValue = """
                {"host":{"host":"signature-db"},"type":2,"clock":%d,"value":"ERROR Order %d failed"}
                """;
        String batch = logValue.formatted(start.plusSeconds(60).getEpochSecond(), 7)
                + logValue.formatted(start.plusSeconds(70).getEpochSecond(), 23)
                + logValue.formatted(start.plusSeconds(80).getEpochSecond(), 12).replace("failed", "timed out");
        for (String delivery : List.of(batch, batch, logValue.formatted(start.getEpochSecond(), 1))) {
            var result = mvc.perform(post("/zabbix/connector/values").header("Authorization", "Bearer conn")
                            .contentType("application/x-ndjson").content(delivery))
                    .andExpect(request().asyncStarted()).andReturn();
            mvc.perform(asyncDispatch(result)).andExpect(status().isOk());
        }
        assertThat(signatures.counts(start.minusSeconds(1), start.plusSeconds(60))).containsEntry("signature-db", 1L);
        assertThat(signatures.counts(start.minusSeconds(1), start.plusSeconds(80))).containsEntry("signature-db", 2L);
        assertThat(signatures.counts(start, start.plusSeconds(300))).containsEntry("signature-db", 1L);
        assertThat(signatures.counts(start.plusSeconds(80), start.plusSeconds(380))).containsEntry("signature-db", 0L);
    }

    @Test
    @Transactional
    void shiftCountsTransitionsAndDisclosesOnlyFullyVisibleAnalysesCompletedDuringTheShift() throws Exception {
        UUID group = shiftAnalysis("\"1970-01-01T00:01:40Z\"", List.of(3101L, 3102L));
        UUID late = shiftAnalysis("\"1970-01-01T00:03:19.999999999Z\"", List.of(3109L));
        shiftAnalysis("150.5", List.of(3107L, 3108L));
        shiftAnalysis("\"1970-01-01T00:03:20Z\"", List.of(3110L));
        shiftAnalysis("null", List.of(3111L));
        shiftAnalysis("150", List.of(3112L));
        String path = "/api/shift-summary";
        mvc.perform(get(path + "/analysis-events").param("from", "100").param("to", "200")
                        .header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(5));
        var ids = List.of(3101L, 3102L, 3103L, 3104L, 3105L);
        when(zabbix.problemPeriods(ids)).thenReturn(List.of(
                new ProblemPeriod(3101, 90, "Закрыта в начале смены", 4, 100),
                new ProblemPeriod(3102, 100, "Короткий сбой", 5, 150),
                new ProblemPeriod(3103, 160, "Нет ответа", 3, 0),
                new ProblemPeriod(3104, 95, "Закрыта на правой границе", 5, 200),
                new ProblemPeriod(3105, 120, "Закрыта позднее", 1, 210)));
        // 3109 закрылась раньше смены, у каскада 3107+3108 видна только первая проблема.
        String body = """
                {"problems":[3101,3102,3103,3104,3105,3101],"analyses":[3101,3102,3107,3109,3110,3111,3112]}""";
        mvc.perform(post(path).param("from", "100").param("to", "200").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Advisor-Token", "ui").content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.started.total").value(3))
                .andExpect(jsonPath("$.resolved.total").value(2)).andExpect(jsonPath("$.open.total").value(3))
                .andExpect(jsonPath("$.open.examples.length()").value(2))
                .andExpect(jsonPath("$.open.examples[0]").value("Закрыта на правой границе"))
                .andExpect(jsonPath("$.analyses.total").value(2))
                .andExpect(jsonPath("$.analyses.examples[0].incidentId").value(late.toString()))
                .andExpect(jsonPath("$.analyses.examples[1].incidentId").value(group.toString()));
        mvc.perform(post(path).param("from", "200").param("to", "200").contentType(MediaType.APPLICATION_JSON)
                        .header("X-Advisor-Token", "ui").content(body)).andExpect(status().isBadRequest());
        mvc.perform(post(path).param("from", "100").param("to", "200").contentType(MediaType.APPLICATION_JSON)
                        .content(body)).andExpect(status().isUnauthorized());
    }

    private UUID shiftAnalysis(String completedJson, List<Long> ids) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, status, analysis_status, analysis)
                VALUES (:id, :first, '5xx', 3, to_timestamp(10), 'RESOLVED', 'DONE',
                    jsonb_build_object('completedAt', CAST(:at AS jsonb), 'explanation', jsonb_build_object('summary', 'Сбой БД')))
                """).param("id", id).param("first", ids.getFirst()).param("at", completedJson).update();
        for (Long event : ids) {
            jdbc.sql("""
                    INSERT INTO incident_problem (event_id, incident_id, trigger_name, severity, started_at)
                    VALUES (:event, :id, '5xx', 3, to_timestamp(10))
                    """).param("event", event).param("id", id).update();
        }
        return id;
    }

    @Test
    void anotherInstanceRejectsReanalysisDuringPublicationAndDoesNotRecoverAnActiveRun() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, status, analysis_status)
                VALUES (:id, 8401, '5xx', 3, now(), 'OPEN', 'PENDING')
                """).param("id", id).update();
        var running = new CountDownLatch(1);
        var storeResult = new CountDownLatch(1);
        var publishing = new CountDownLatch(1);
        var finishPublication = new CountDownLatch(1);
        AnalysisService worker = mock(AnalysisService.class);
        doAnswer(call -> {
            if (incidents.claimAnalysis(id).isEmpty()) {
                return null;
            }
            running.countDown();
            if (!storeResult.await(10, TimeUnit.SECONDS)) {
                return null;
            }
            jdbc.sql("UPDATE incident SET analysis_status = 'DONE' WHERE id = :id").param("id", id).update();
            publishing.countDown();
            finishPublication.await(10, TimeUnit.SECONDS);
            return null;
        }).when(worker).analyze(id);
        var first = new AnalysisScheduler(worker, incidents, locks, properties);
        try {
            assertThat(first.reanalyze(id)).isEqualTo(AnalysisScheduler.Reanalysis.ACCEPTED);
            assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();
            scheduler.resumePending();
            assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.RUNNING);

            storeResult.countDown();
            assertThat(publishing.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(incidents.find(id).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
            mvc.perform(post("/api/incidents/{id}/reanalyze", id).header("X-Advisor-Token", "ui"))
                    .andExpect(status().isConflict());
        } finally {
            storeResult.countDown();
            finishPublication.countDown();
            first.destroy();
            jdbc.sql("DELETE FROM incident WHERE id = :id").param("id", id).update();
        }
    }

    @Test
    @Transactional
    void postgresOnlyLetsPendingAnalysisBeClaimedAndRunningAnalysisBlocksManualRequests() throws Exception {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, status, analysis_status)
                VALUES (:id, 8400, '5xx', 3, now(), 'OPEN', 'PENDING')
                """).param("id", id).update();

        assertThat(incidents.claimAnalysis(id)).isPresent();
        assertThat(incidents.claimAnalysis(id)).isEmpty();
        mvc.perform(post("/api/incidents/{id}/reanalyze", id).header("X-Advisor-Token", "ui"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").isNotEmpty());
        assertThat(incidents.requeueInterruptedAnalysis(id)).isTrue();
        assertThat(incidents.claimAnalysis(id)).isPresent();

        mvc.perform(post("/api/incidents/{id}/reanalyze", UUID.randomUUID()).header("X-Advisor-Token", "ui"))
                .andExpect(status().isNotFound());
    }

    @Test
    @Transactional
    void graphVersionsSurviveTagRemovalAndAreExposedOnTheIncident() throws Exception {
        Instant first = Instant.parse("2025-01-02T10:00:00Z");
        var hosts = List.of(IncidentFixtures.host("a", "b"), IncidentFixtures.host("b"));
        catalogs.record(first, hosts);
        catalogs.record(first.plusSeconds(10), hosts);
        var removed = catalogs.record(first.plusSeconds(20), List.of(IncidentFixtures.host("a"), IncidentFixtures.host("b")));
        var atRecovery = catalogs.at(first.plusSeconds(15)).orElseThrow();
        assertThat(atRecovery.hosts()).isEqualTo(hosts);
        assertThat(atRecovery.observedAt()).isEqualTo(first.plusSeconds(10));
        assertThat(catalogs.at(first.plusSeconds(21))).contains(removed);
        assertThat(catalogs.at(first.minusSeconds(1))).isEmpty();

        var snapshot = new TagServiceGraphProvider().build(new Input(first.plusSeconds(15), atRecovery,
                List.of(), List.of(), List.of())).snapshot();
        var incident = IncidentFixtures.incident(46001, "a", "5xx", first);
        incidents.createIfAbsent(incident);
        var window = new TimeWindow(first, first.plusSeconds(15));
        var episode = new EpisodeAnalysis(1, incident.problemEventIds(), window, new TimeWindow(first, first),
                window, List.of(), List.of());
        assertThat(incidents.claimAnalysis(incident.id())).isPresent();
        var source = new Suspect("b", 0.8, first, List.of());
        var deviation = new MetricDeviation("b", "item", "Latency", "ms", 5, 50, first, 3);
        incidents.saveAnalysis(incident.id(), new AnalysisResult(first, List.of("a", "b"), List.of(source),
                List.of(deviation), List.of(), null, first, snapshot, episode), null);
        mvc.perform(get("/api/incidents/" + incident.id()).header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.analysis.graph.availability").value("AVAILABLE"))
                .andExpect(jsonPath("$.analysis.graph.edges[0].caller").value("a"))
                .andExpect(jsonPath("$.analysis.graph.edges[0].target").value("b"))
                .andExpect(jsonPath("$.analysis.graph.edges[0].source").value("HOST_TAG"))
                .andExpect(jsonPath("$.analysis.graph.edges[0].observedAt").exists())
                .andExpect(jsonPath("$.impact.status").value("AVAILABLE"))
                .andExpect(jsonPath("$.impact.source").value("b"))
                .andExpect(jsonPath("$.impact.services.length()").value(1))
                .andExpect(jsonPath("$.impact.services[0].host").value("a"))
                .andExpect(jsonPath("$.impact.services[0].distance").value(1))
                .andExpect(jsonPath("$.impact.services[0].problems[0].eventId").value(46001))
                .andExpect(jsonPath("$.impact.services[0].problems[0].triggerName").value("5xx"));
        jdbc.sql("UPDATE incident SET analysis = analysis - 'episode' WHERE id = :id").param("id", incident.id()).update();
        assertThat(incidents.find(incident.id()).orElseThrow().analysis().episode()).isNull();
        assertThat(incidents.invalidate(incident.id())).isTrue();
        mvc.perform(get("/api/incidents/" + incident.id()).header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.impact.status").value("STALE_ANALYSIS"))
                .andExpect(jsonPath("$.impact.services").isEmpty());
    }

    @Test
    @Transactional
    void delayedRecoverySplitsPersistedEpisodesAndApiExplainsTheRepeat() throws Exception {
        String observation = """
                {"clock":%d,"value":1,"eventid":%d,"name":"%s","hosts":[{"host":"episode-test","name":"API"}],
                 "tags":[{"tag":"metric","value":"latency"}]}
                """.replace("\n", "");
        events(observation.formatted(1750000000, 48101, "latency above threshold"));
        events(observation.formatted(1750000240, 48102, "renamed trigger"));
        UUID firstId = incidents.findByEventId(48101).orElseThrow().id();
        assertThat(incidents.findByEventId(48102).orElseThrow().id()).isEqualTo(firstId);
        analysis.analyze(firstId);
        var stale = incidents.find(firstId).orElseThrow().analysis();

        String ok = "{\"clock\":1750000120,\"value\":0,\"eventid\":48103,\"p_eventid\":48101}";
        events(ok);
        events(ok);
        var second = incidents.findByEventId(48102).orElseThrow();
        assertThat(second.id()).isNotEqualTo(firstId);
        assertThat(incidents.find(firstId).orElseThrow().problemEventIds()).containsExactly(48101L);
        assertThat(incidents.claimAnalysis(firstId)).isPresent();
        assertThat(incidents.saveAnalysis(firstId, stale, null)).isFalse();
        assertThat(incidents.requeueInterruptedAnalysis(firstId)).isTrue();
        analysis.analyze(firstId);
        analysis.analyze(second.id());
        mvc.perform(get("/api/incidents/" + second.id()).header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.analysis.episode.previous[0].incidentId").value(firstId.toString()))
                .andExpect(jsonPath("$.analysis.episode.previous[0].href").value("/api/incidents/" + firstId))
                .andExpect(jsonPath("$.analysis.episode.previous[0].kind").value("POSSIBLE_REPEAT"))
                .andExpect(jsonPath("$.analysis.episode.previous[0].previousEventId").value(48101))
                .andExpect(jsonPath("$.analysis.episode.previous[0].reason",
                        org.hamcrest.Matchers.containsString("metric=latency")))
                .andExpect(jsonPath("$.analysis.explanation.details", org.hamcrest.Matchers.containsString(firstId.toString())));
        assertThat(incidents.find(firstId).orElseThrow().analysis().episode().loadWindow().to())
                .isEqualTo(Instant.ofEpochSecond(1750000120));
    }

    @Test
    @Transactional
    void orphanRecoveryIsDurableUntilItsProblemArrives() throws Exception {
        events("{\"clock\":1750000070,\"value\":0,\"eventid\":48203,\"p_eventid\":48201}");
        assertThat(incidents.pendingRecovery(48201)).contains(Instant.ofEpochSecond(1750000070));
        events("{\"clock\":1750000000,\"value\":1,\"eventid\":48201,\"name\":\"disk\",\"hosts\":[{\"host\":\"disk-test\"}]}");
        assertThat(incidents.findByEventId(48201).orElseThrow().resolvedAt()).isEqualTo(Instant.ofEpochSecond(1750000070));
        assertThat(incidents.pendingRecovery(48201)).isEmpty();
    }

    @Test
    @Transactional
    void retentionDeletesOnlyExpiredRecords() throws Exception {
        mvc.perform(post("/api/settings/retention").header("X-Advisor-Token", "ui")
                        .header("X-Advisor-Retention-Token", "admin-settings").contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"incidents":"30d","llmAudit":"7d"}
                                """))
                .andExpect(status().isOk());

        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, resolved_at,
                                      status, analysis_status)
                VALUES (gen_random_uuid(), 3601, 'old resolved', 2, now() - interval '60 days',
                        now() - interval '31 days', 'RESOLVED', 'DONE'),
                       (gen_random_uuid(), 3602, 'recently resolved', 2, now() - interval '60 days',
                        now() - interval '29 days', 'RESOLVED', 'DONE'),
                       (gen_random_uuid(), 3603, 'still open', 2, now() - interval '60 days',
                        NULL, 'OPEN', 'DONE')
                """).update();
        jdbc.sql("""
                INSERT INTO incident_problem (event_id, incident_id, trigger_name, severity, started_at, resolved_at)
                SELECT problem_event_id, id, trigger_name, severity, started_at, resolved_at
                FROM incident WHERE problem_event_id BETWEEN 3601 AND 3603
                """).update();
        jdbc.sql("""
                INSERT INTO feedback (incident_id, verdict)
                SELECT id, 'CORRECT' FROM incident WHERE problem_event_id BETWEEN 3601 AND 3602
                """).update();
        jdbc.sql("""
                INSERT INTO llm_audit (created_at, purpose, request, duration_ms)
                VALUES (now() - interval '8 days', 'retention-expired', 'request', 1),
                       (now() - interval '6 days', 'retention-recent', 'request', 1)
                """).update();

        retentionCleanup.deleteExpired();

        assertThat(jdbc.sql("SELECT problem_event_id FROM incident WHERE problem_event_id BETWEEN 3601 AND 3603")
                .query(Long.class).list()).containsExactlyInAnyOrder(3602L, 3603L);
        assertThat(jdbc.sql("SELECT event_id FROM incident_problem WHERE event_id BETWEEN 3601 AND 3603")
                .query(Long.class).list()).containsExactlyInAnyOrder(3602L, 3603L);
        assertThat(jdbc.sql("SELECT incident_id FROM feedback").query(UUID.class).list())
                .containsExactly(jdbc.sql("SELECT id FROM incident WHERE problem_event_id = 3602")
                        .query(UUID.class).single());
        assertThat(jdbc.sql("SELECT purpose FROM llm_audit WHERE purpose LIKE 'retention-%'")
                .query(String.class).list()).containsExactly("retention-recent");
    }

    @Test
    @Transactional
    void onlyZabbixAdminsCanChangeRetentionSettings() throws Exception {
        String path = "/api/settings/retention";
        String valid = "{\"incidents\":\"30d\",\"llmAudit\":\"7d\"}";
        mvc.perform(post(path).header("X-Advisor-Retention-Token", "admin-settings")
                        .contentType(MediaType.APPLICATION_JSON).content(valid))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(path).header("X-Advisor-Token", "ui")
                        .contentType(MediaType.APPLICATION_JSON).content(valid))
                .andExpect(status().isForbidden());
        mvc.perform(get(path).header("X-Advisor-Token", "ui"))
                .andExpect(status().isForbidden());
        mvc.perform(get(path).header("X-Advisor-Token", "ui").header("X-Advisor-Retention-Token", "admin-settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incidents").value("60d"))
                .andExpect(jsonPath("$.llmAudit").value("14d"));

        mvc.perform(post(path).header("X-Advisor-Token", "ui").header("X-Advisor-Retention-Token", "admin-settings")
                        .contentType(MediaType.APPLICATION_JSON).content(valid))
                .andExpect(status().isOk());
        mvc.perform(post(path).header("X-Advisor-Token", "ui").header("X-Advisor-Retention-Token", "admin-settings")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"incidents\":\"0d\",\"llmAudit\":\"2d\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).header("X-Advisor-Token", "ui").header("X-Advisor-Retention-Token", "admin-settings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.incidents").value("30d"))
                .andExpect(jsonPath("$.llmAudit").value("7d"));
    }

    @Test
    void problemFromConnectorBecomesIncidentAndRecoveryResolvesIt() throws Exception {
        String problem = """
                {"clock":1761739200,"ns":0,"value":1,"eventid":1001,"name":"database: задержка выше 1 с","severity":2,"hosts":[{"host":"database","name":"database"}],"groups":["test-server"],"tags":[{"tag":"service","value":"database"}]}
                """;
        mvc.perform(post("/zabbix/connector/events").header("Authorization", "Bearer conn")
                        .contentType("application/x-ndjson").content(problem))
                .andExpect(status().isOk());

        mvc.perform(get("/api/incidents").header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].problemEventId").value(1001))
                .andExpect(jsonPath("$[0].status").value("OPEN"))
                .andExpect(jsonPath("$[0].analysisStatus").value("PENDING"))
                .andExpect(jsonPath("$[0].hosts[0].host").value("database"));

        String recovery = "{\"clock\":1761739500,\"ns\":0,\"value\":0,\"eventid\":1002,\"p_eventid\":1001}\n";
        mvc.perform(post("/zabbix/connector/events").header("Authorization", "Bearer conn")
                        .contentType("application/x-ndjson").content(recovery))
                .andExpect(status().isOk());

        mvc.perform(get("/api/incidents").header("X-Advisor-Token", "ui"))
                .andExpect(jsonPath("$[0].status").value("RESOLVED"));
    }

    /** Два порога одной метрики на одном хосте доступны и при пустой карте. */
    @Test
    void relatedProblemsAreOneIncidentResolvedWithTheLastProblem() throws Exception {
        events("""
                {"clock":1761700000,"ns":0,"value":1,"eventid":2001,"name":"payments: задержка выше 1 с","severity":2,"hosts":[{"host":"payments","name":"payments"}],"tags":[{"tag":"metric","value":"latency"}]}
                {"clock":1761700020,"ns":0,"value":1,"eventid":2002,"name":"payments: задержка выше 3 с","severity":3,"hosts":[{"host":"payments","name":"payments"}],"tags":[{"tag":"metric","value":"latency"}]}
                """);
        events("""
                {"clock":1761700020,"ns":0,"value":1,"eventid":2002,"name":"payments: задержка выше 3 с","severity":3,"hosts":[{"host":"payments","name":"payments"}],"tags":[{"tag":"metric","value":"latency"}]}
                """);

        JsonNode incident = incidentWithEvent(2001);
        assertThat(incident.get("problemCount").asInt()).isEqualTo(2);
        assertThat(incident.get("severity").asInt()).isEqualTo(3);
        String id = incident.get("id").asText();
        mvc.perform(get("/api/incidents/" + id).header("X-Advisor-Token", "ui"))
                .andExpect(jsonPath("$.problems.length()").value(2))
                .andExpect(jsonPath("$.problems[1].eventId").value(2002))
                .andExpect(jsonPath("$.problems[1].triggerName").value("payments: задержка выше 3 с"));

        events("{\"clock\":1761700100,\"ns\":0,\"value\":0,\"eventid\":2003,\"p_eventid\":2001}\n");
        assertThat(incidentWithEvent(2001).get("status").asText()).isEqualTo("OPEN");
        events("{\"clock\":1761700200,\"ns\":0,\"value\":0,\"eventid\":2004,\"p_eventid\":2002}\n");
        assertThat(incidentWithEvent(2001).get("status").asText()).isEqualTo("RESOLVED");
        assertThat(incidentWithEvent(2001).get("resolvedAt").asText()).startsWith("2025-10-29T01:10:00");
    }

    @Test
    @Transactional
    void repeatedPlaybookFindsOnlyEarlierCompletedMatchesAcrossHistory() throws Exception {
        String report = """
                {"suspects":[{"host":"database","score":0.8}],
                 "deviations":[{"host":"database","metric":"error rate","itemId":"1"},
                               {"host":"database","metric":"error rate","itemId":"2"}],
                 "logEvidence":[{"host":"orders","pattern":"database timeout ?","count":4}],
                 "explanation":{"summary":"database returned errors"}}
                """;
        UUID previous = similarityFixture(1801, 0, 1, report);
        UUID current = similarityFixture(1802, 60, 61, report.replace("0.8", "0.5"));
        similarityFixture(1803, 62, 63, report); // future
        similarityFixture(1804, 59, 62, report); // overlapping
        similarityFixture(1805, 58, 59, report.replace("error rate", "latency").replace("database timeout ?", "retry ?"));
        jdbc.sql("INSERT INTO feedback (incident_id, verdict, actual_source, comment) VALUES (:id, 'WRONG', 'orders', 'pool resized')")
                .param("id", previous).update();
        mvc.perform(get("/api/incidents/{id}/similar", current).header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].id").value(previous.toString()))
                .andExpect(jsonPath("$[0].sameSource").value(true)).andExpect(jsonPath("$[0].commonMetrics").value(1))
                .andExpect(jsonPath("$[0].commonLogPatterns").value(1))
                .andExpect(jsonPath("$[0].eventIds[0]").value("1801"))
                .andExpect(jsonPath("$[0].feedback[0].comment").value("pool resized"));
        mvc.perform(get("/api/incidents/{id}/similar", previous).header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get("/api/incidents/{id}/similar", UUID.randomUUID()).header("X-Advisor-Token", "ui"))
                .andExpect(status().isNotFound());
    }

    private UUID similarityFixture(long event, int startDay, int endDay, String report) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO incident (id, problem_event_id, trigger_name, severity, started_at, resolved_at,
                                      status, analysis_status, analysis)
                VALUES (:id, :event, '5xx', 3, timestamptz '2026-01-01 00:00Z' + :start * interval '1 day',
                        timestamptz '2026-01-01 00:00Z' + :endDay * interval '1 day', 'RESOLVED', 'DONE', cast(:report as jsonb))""")
                .param("id", id).param("event", event).param("start", startDay).param("endDay", endDay).param("report", report).update();
        return id;
    }

    private void events(String ndjson) throws Exception {
        mvc.perform(post("/zabbix/connector/events").header("Authorization", "Bearer conn")
                        .contentType("application/x-ndjson").content(ndjson))
                .andExpect(status().isOk());
    }

    private JsonNode incidentWithEvent(long eventId) throws Exception {
        String body = mvc.perform(get("/api/incidents").header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        for (JsonNode i : json.readTree(body)) {
            if (i.get("problemEventId").asLong() == eventId) {
                return i;
            }
        }
        throw new AssertionError("нет инцидента с проблемой " + eventId + ": " + body);
    }

    @Test
    void tokensAreRequired() throws Exception {
        mvc.perform(get("/api/incidents")).andExpect(status().isUnauthorized());
        mvc.perform(post("/zabbix/connector/events").content("{}")).andExpect(status().isUnauthorized());
    }

    @Test
    @Transactional
    void labelRetriesOnlyUpdateTheEndOfTheSameFault() throws Exception {
        String id = "label-retry-" + UUID.randomUUID();
        Instant start = Instant.parse("2026-10-29T12:00:00.123456789Z");
        Instant canonicalStart = Instant.parse("2026-10-29T12:00:00.123457Z");
        FaultLabel original = new FaultLabel("scenario-retry", id, "LATENCY", "database", start, start.plusSeconds(60));
        postLabel(original, 202);
        postLabel(original, 202);
        FaultLabel updated = new FaultLabel(original.scenarioId(), id, original.type(), original.source(),
                start, start.plusSeconds(120).plusNanos(99));
        postLabel(updated, 202);
        FaultLabel stored = new FaultLabel(original.scenarioId(), id, original.type(), original.source(),
                canonicalStart, canonicalStart.plusSeconds(120));
        assertThat(labels.find("scenario-retry")).containsExactly(stored);
        postLabel(new FaultLabel(original.scenarioId(), id, original.type(), original.source(),
                canonicalStart.plusNanos(1), canonicalStart.plusSeconds(120)), 202);
        assertThat(labels.find("scenario-retry")).containsExactly(stored);

        for (FaultLabel conflict : java.util.List.of(
                new FaultLabel("different", id, original.type(), original.source(), start, start.plusSeconds(180)),
                new FaultLabel(original.scenarioId(), id, "different", original.source(), start, start.plusSeconds(180)),
                new FaultLabel(original.scenarioId(), id, original.type(), "different", start, start.plusSeconds(180)),
                new FaultLabel(original.scenarioId(), id, original.type(), original.source(),
                        start.plusNanos(1000), start.plusSeconds(180)))) {
            postLabel(conflict, 409);
            assertThat(labels.find("scenario-retry")).containsExactly(stored);
        }
        FaultLabel shortened = new FaultLabel(original.scenarioId(), id, original.type(), original.source(), start, start);
        postLabel(shortened, 202);
        assertThat(labels.find("scenario-retry")).containsExactly(new FaultLabel(
                original.scenarioId(), id, original.type(), original.source(), canonicalStart, canonicalStart));
    }

    @Test
    @Transactional
    void nanosecondBoundsAreRoundedAcrossEpochAndSecond() throws Exception {
        String scenario = "label-precision-" + UUID.randomUUID();
        FaultLabel beforeEpoch = new FaultLabel(scenario, UUID.randomUUID().toString(), "type", "source",
                Instant.parse("1969-12-31T23:59:59.999999999Z"), Instant.parse("1970-01-01T00:00:00.000000999Z"));
        FaultLabel secondBoundary = new FaultLabel(scenario, UUID.randomUUID().toString(), "type", "source",
                Instant.parse("2026-10-29T12:00:00.999999999Z"), Instant.parse("2026-10-29T12:00:01.000001999Z"));
        postLabel(beforeEpoch, 202);
        postLabel(secondBoundary, 202);
        postLabel(beforeEpoch, 202);
        postLabel(secondBoundary, 202);
        assertThat(labels.find(scenario)).containsExactly(
                new FaultLabel(scenario, beforeEpoch.faultId(), "type", "source",
                        Instant.EPOCH, Instant.parse("1970-01-01T00:00:00.000001Z")),
                new FaultLabel(scenario, secondBoundary.faultId(), "type", "source",
                        Instant.parse("2026-10-29T12:00:01Z"), Instant.parse("2026-10-29T12:00:01.000002Z")));
    }

    @Test
    @Transactional
    void retriesLabelsWrittenByLegacyTimestampBinding() throws Exception {
        String scenario = "legacy-label-" + UUID.randomUUID();
        for (String[] times : java.util.List.of(
                new String[] {"2026-10-29T12:00:00.123456499Z", "2026-10-29T12:00:00.123456Z"},
                new String[] {"2026-10-29T12:00:00.123456500Z", "2026-10-29T12:00:00.123457Z"},
                new String[] {"1969-12-31T23:59:59.999998499Z", "1969-12-31T23:59:59.999998Z"},
                new String[] {"1969-12-31T23:59:59.999998500Z", "1969-12-31T23:59:59.999999Z"},
                new String[] {"1969-12-31T23:59:59.999999500Z", "1970-01-01T00:00:00Z"},
                new String[] {"2026-10-29T12:00:00.999999499Z", "2026-10-29T12:00:00.999999Z"},
                new String[] {"2026-10-29T12:00:00.999999500Z", "2026-10-29T12:00:01Z"})) {
            Instant originalStart = Instant.parse(times[0]);
            Instant expectedStart = Instant.parse(times[1]);
            FaultLabel legacy = new FaultLabel(scenario, UUID.randomUUID().toString(), "type", "source",
                    originalStart, originalStart.plusSeconds(1));
            // Reproduce the old repository: bind Timestamp.from without pre-normalization.
            jdbc.sql("""
                    INSERT INTO fault_label (fault_id, scenario_id, type, source, started_at, ended_at)
                    VALUES (:id, :scenario, :type, :source, :start, :end)
                    """).param("id", legacy.faultId()).param("scenario", scenario)
                    .param("type", legacy.type()).param("source", legacy.source())
                    .param("start", Timestamp.from(legacy.start())).param("end", Timestamp.from(legacy.end())).update();
            assertThat(labels.find(scenario)).contains(new FaultLabel(scenario, legacy.faultId(), "type", "source",
                    expectedStart, expectedStart.plusSeconds(1)));
            FaultLabel retry = new FaultLabel(scenario, legacy.faultId(), "type", "source",
                    originalStart, originalStart.plusSeconds(2));
            postLabel(retry, 202);
            assertThat(labels.find(scenario)).contains(new FaultLabel(scenario, legacy.faultId(), "type", "source",
                    expectedStart, expectedStart.plusSeconds(2)));
        }
    }

    @Test
    @Transactional
    void malformedLabelsAreRejectedWithoutWriting() throws Exception {
        String valid = """
                {"scenarioId":"malformed-scenario","faultId":"malformed-fault","type":"LATENCY","source":"database",
                 "start":"2026-10-29T12:00:00Z","end":"2026-10-29T12:05:00Z"}
                """;
        for (String payload : java.util.List.of(
                "{", "null", valid.replace("\"scenarioId\":\"malformed-scenario\",", ""),
                valid.replace("\"faultId\":\"malformed-fault\"", "\"faultId\":null"),
                valid.replace("\"type\":\"LATENCY\"", "\"type\":\" \""),
                valid.replace("\"source\":\"database\"", "\"source\":null"),
                valid.replace("2026-10-29T12:00:00Z", "not-a-date"),
                valid.replace("2026-10-29T12:00:00Z", "0000-12-31T23:59:59.999999999Z"),
                valid.replace("2026-10-29T12:05:00Z", "+10000-01-01T00:00:00Z"),
                valid.replace("2026-10-29T12:05:00Z", "9999-12-31T23:59:59.999999500Z"),
                valid.replace("2026-10-29T12:05:00Z", "2026-10-29T11:59:59Z"),
                valid.replace("2026-10-29T12:00:00Z", "2026-10-29T12:00:00.000000999Z")
                        .replace("2026-10-29T12:05:00Z", "2026-10-29T12:00:00.000000001Z"))) {
            mvc.perform(post("/api/v1/labels").contentType(MediaType.APPLICATION_JSON).content(payload))
                    .andExpect(status().isBadRequest());
        }
        assertThat(labels.find("malformed-scenario")).isEmpty();
    }

    private void postLabel(FaultLabel label, int statusCode) throws Exception {
        var result = mvc.perform(post("/api/v1/labels").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsBytes(label)))
                .andExpect(status().is(statusCode));
        if (statusCode == 409) {
            result.andExpect(jsonPath("$.error").value(org.hamcrest.Matchers.containsString("faultId")));
        }
    }

    @Test
    void labelsFromTestServerAreEvaluated() throws Exception {
        mvc.perform(post("/api/v1/labels").contentType(MediaType.APPLICATION_JSON).content("""
                        {"scenarioId":"s1","faultId":"database-1","type":"LATENCY_SPIKE","source":"database",
                         "start":"2026-10-29T12:00:00Z","end":"2026-10-29T12:05:00Z"}"""))
                .andExpect(status().isAccepted());

        mvc.perform(get("/api/evaluation").param("scenarioId", "s1").header("X-Advisor-Token", "ui"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.faults").value(1));
    }
}
