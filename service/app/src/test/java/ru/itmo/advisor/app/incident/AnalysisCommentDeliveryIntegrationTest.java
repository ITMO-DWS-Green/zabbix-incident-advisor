package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.AnalysisCommentRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;

@SpringBootTest(properties = {"advisor.incident.catch-up-interval=0", "advisor.zabbix.token=test",
        "advisor.comments.poll-interval=3600000"})
@Testcontainers
class AnalysisCommentDeliveryIntegrationTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired AnalysisService analysis;
    @Autowired AnalysisCommentRepository comments;
    @Autowired IncidentRepository incidents;
    @Autowired TransactionTemplate transactions;
    @Autowired AdvisorProperties properties;
    @Autowired JdbcClient jdbc;
    @Autowired TaskScheduler taskScheduler;
    @Autowired @Qualifier("analysisCommentScheduler") TaskScheduler commentScheduler;
    @MockitoBean ZabbixApi zabbix;

    @Test
    void commentsUseSeparateScheduler() {
        assertThat(commentScheduler).isNotSameAs(taskScheduler);
    }

    @Test
    void retriesFromPostgresWithoutReanalysisAndPublishesForLateProblem() {
        Instant start = Instant.now().minusSeconds(30);
        var incident = IncidentFixtures.incident(8301, "orders", "error rate", start);
        incidents.createIfAbsent(incident);
        when(zabbix.events(List.of("8301"))).thenReturn(List.of(event("8301", List.of())));
        doThrow(new IllegalStateException("Zabbix HTTP 503")).doNothing()
                .when(zabbix).comment(eq("8301"), anyString());

        analysis.analyze(incident.id());

        var completed = incidents.find(incident.id()).orElseThrow();
        assertThat(completed.analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(completed.analysis()).isNotNull();
        assertThat(pendingEvents(incident.id())).containsExactly(8301L);
        assertThat(comments.due(incident.id(), 1)).isEmpty();

        var restarted = new AnalysisCommentDelivery(comments, transactions, zabbix, properties);
        restarted.retryDue();
        verify(zabbix).comment(eq("8301"), anyString());
        makeDue(incident.id());
        restarted.retryDue();
        restarted.retryDue();

        var sent = ArgumentCaptor.forClass(String.class);
        verify(zabbix, times(2)).comment(eq("8301"), sent.capture());
        assertThat(sent.getAllValues()).containsOnly(sent.getValue());
        assertThat(sent.getValue()).endsWith(completed.analysis().explanation().summary());
        assertThat(pendingEvents(incident.id())).isEmpty();
        assertThat(incidents.find(incident.id()).orElseThrow().analysis()).isEqualTo(completed.analysis());

        var lateProblem = IncidentFixtures.incident(8302, "orders", "latency", start.plusSeconds(5))
                .problems().getFirst();
        incidents.addProblem(incident.id(), lateProblem).orElseThrow();
        when(zabbix.events(List.of("8302"))).thenReturn(List.of(event("8302", List.of())));
        doThrow(new IllegalStateException("Zabbix HTTP 503")).doNothing()
                .when(zabbix).comment(eq("8302"), anyString());
        analysis.analyze(incident.id());

        assertThat(incidents.find(incident.id()).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(pendingEvents(incident.id())).contains(8302L);
        makeDue(incident.id());
        restarted.retryDue();
        verify(zabbix, times(2)).comment(eq("8302"), anyString());
        assertThat(pendingEvents(incident.id())).isEmpty();
    }

    @Test
    void recognizesCommentAcceptedBeforeTimeout() {
        var incident = IncidentFixtures.incident(8303, "billing", "timeout", Instant.now().minusSeconds(30));
        incidents.createIfAbsent(incident);
        var accepted = new AtomicReference<String>();
        when(zabbix.events(List.of("8303"))).thenAnswer(call -> {
            String message = accepted.get();
            var history = message == null ? List.<Event.Acknowledge>of()
                    : List.of(new Event.Acknowledge("1", "1", Instant.now().getEpochSecond(), message, 4));
            return List.of(event("8303", history));
        });
        doAnswer(call -> {
            accepted.set(call.getArgument(1));
            throw new IllegalStateException("Zabbix timeout");
        }).when(zabbix).comment(eq("8303"), anyString());

        analysis.analyze(incident.id());
        assertThat(pendingEvents(incident.id())).containsExactly(8303L);
        assertThat(incidents.find(incident.id()).orElseThrow().analysisStatus()).isEqualTo(AnalysisStatus.DONE);
        assertThat(accepted.get()).startsWith(AnalysisService.COMMENT_PREFIX + "[delivery:");

        makeDue(incident.id());
        var restarted = new AnalysisCommentDelivery(comments, transactions, zabbix, properties);
        restarted.retryDue();
        restarted.retryDue();

        assertThat(pendingEvents(incident.id())).isEmpty();
        verify(zabbix).comment(eq("8303"), anyString());
    }

    private List<Long> pendingEvents(UUID incidentId) {
        return jdbc.sql("SELECT event_id FROM analysis_comment WHERE incident_id = :id")
                .param("id", incidentId).query(Long.class).list();
    }

    private void makeDue(UUID incidentId) {
        jdbc.sql("UPDATE analysis_comment SET next_attempt_at = now() WHERE incident_id = :id")
                .param("id", incidentId).update();
    }

    private static Event event(String id, List<Event.Acknowledge> history) {
        return new Event(id, 0, 0, id, Instant.now().getEpochSecond(), 0, 1, "test", 3,
                null, null, List.of(), List.of(), history);
    }
}
