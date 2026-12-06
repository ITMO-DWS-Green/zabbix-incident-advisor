package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import ru.itmo.advisor.app.storage.ExpectedEventRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.ZabbixEvent;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;

@SpringBootTest(properties = {"advisor.incident.catch-up-interval=0", "advisor.security.ui-token=ui",
        "advisor.security.connector-token=connector", "ADVISOR_RETENTION_ADMIN_TOKEN=settings"})
@AutoConfigureMockMvc
@Testcontainers
@Sql(statements = "TRUNCATE expected_window, expected_window_event, incident_pending_recovery, incident CASCADE")
class ExpectedWindowIntegrationTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    private static final String PATH = "/api/settings/expected-windows";
    private static final Instant RUN = Instant.parse("2026-03-05T02:00:00Z");
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired IncidentRepository incidents;
    @Autowired ExpectedEventRepository expected;
    @Autowired IncidentService intake;
    @Autowired CatchUpService catchUp;
    @MockitoBean AnalysisScheduler scheduler;
    @MockitoBean ZabbixApi zabbix;
    @MockitoSpyBean Clock clock;

    @BeforeEach
    void beforeRun() {
        doReturn(RUN.minusSeconds(120)).when(clock).instant();
    }

    @Test
    void dailyBackupNeedsConfirmationAndOnlyItsMatchingProblemsAreSuppressed() throws Exception {
        for (int day = 4; day >= 2; day--) {
            run(day, RUN.minus(day, ChronoUnit.DAYS).plusSeconds(day * 5L), 300);
        }
        JsonNode suggestion = onlySuggestion();
        assertThat(suggestion.path("occurrences").asInt()).isEqualTo(3);
        assertThat(suggestion.at("/window/weekday").isNull()).isTrue();
        assertThat(suggestion.at("/window/startUtc").asText()).isEqualTo("01:59:00");
        String confirmation = PATH + "/" + suggestion.required("id").asText() + "/confirm";
        mvc.perform(post(confirmation)).andExpect(status().isUnauthorized());
        mvc.perform(post(confirmation).header("X-Advisor-Token", "ui")).andExpect(status().isForbidden());
        mvc.perform(admin(post(PATH + "/" + UUID.randomUUID() + "/confirm"))).andExpect(status().isNotFound());

        run(10, RUN.minus(1, ChronoUnit.DAYS).plusSeconds(10), 300);
        assertThat(incidents.findByEventId(10)).isPresent();
        mvc.perform(admin(post(confirmation))).andExpect(status().isNoContent());
        mvc.perform(admin(post(confirmation))).andExpect(status().isNoContent());
        assertThat(windows().required("confirmed")).hasSize(1);
        clearInvocations(scheduler);

        var backup = problem(11, "database", "backup", 3, RUN);
        send(backup, backup);
        assertThat(expected.openIds()).containsExactly(11L);
        send(ok(11, RUN.plusSeconds(300)));
        send(backup, ok(11, RUN.plusSeconds(300)));
        send(ok(12, RUN.plusSeconds(300))); // OK доставлен до PROBLEM
        send(problem(12, "database", "backup", 3, RUN));
        assertThat(incidents.findByEventId(11)).isEmpty();
        assertThat(incidents.findByEventId(12)).isEmpty();
        assertThat(expected.openIds()).isEmpty();
        verifyNoInteractions(scheduler);
        assertThat(windows().at("/confirmed/0/suppressed").asLong()).isEqualTo(2);

        send(problem(20, "database", "connection errors", 3, RUN), problem(21, "orders", "backup", 3, RUN),
                problem(22, "database", "backup", 4, RUN), problem(23, "database", "backup", 3, RUN.plusSeconds(900)),
                problem(24, "database", "backup", 3, RUN.minus(1, ChronoUnit.DAYS)));
        for (long id = 20; id <= 24; id++) assertThat(incidents.findByEventId(id)).isPresent();

        mvc.perform(admin(delete(PATH + "/" + suggestion.required("id").asText()))).andExpect(status().isNoContent());
        send(backup, problem(25, "database", "backup", 3, RUN));
        assertThat(incidents.findByEventId(11)).isEmpty();
        assertThat(incidents.findByEventId(25)).isPresent();
    }

    @Test
    void lateOrMissingRecoveryReleasesOriginalProblemOnceAndCatchUpCanSupplyAnOnTimeRecovery() throws Exception {
        for (int day = 1; day <= 3; day++) run(day, RUN.minus(day, ChronoUnit.DAYS), 300);
        confirm(onlySuggestion());
        clearInvocations(scheduler);
        send(problem(30, "database", "backup", 3, RUN));
        // problem.get уже не показывает закрытую проблему. Догон находит её по сохранённому event_id.
        when(zabbix.events(List.of("30"))).thenReturn(List.of(event("30", RUN, "130")));
        when(zabbix.events(List.of("130"))).thenReturn(List.of(event("130", RUN.plusSeconds(300), "0")));
        catchUp.catchUp();
        assertThat(expected.openIds()).isEmpty();
        assertThat(incidents.findByEventId(30)).isEmpty();
        verifyNoInteractions(scheduler);

        send(problem(31, "database", "backup", 3, RUN), ok(31, RUN.plusSeconds(361)));
        assertThat(incidents.findByEventId(31).orElseThrow().resolvedAt()).isEqualTo(RUN.plusSeconds(361));
        var open = problem(32, "database", "backup", 3, RUN);
        send(open);
        assertThat(incidents.findByEventId(32)).isEmpty();
        doReturn(RUN.plusSeconds(360)).when(clock).instant();
        intake.releaseOverruns();
        var released = incidents.findByEventId(32).orElseThrow();
        assertThat(released.startedAt()).isEqualTo(RUN);
        assertThat(released.resolvedAt()).isNull();
        intake.releaseOverruns();
        send(open);
        verify(scheduler, times(1)).scheduleDefault(released.id());
        send(ok(32, RUN.plusSeconds(480)));
        assertThat(incidents.findByEventId(32).orElseThrow().resolvedAt()).isEqualTo(RUN.plusSeconds(480));
    }

    @Test
    void weeklyWindowCrossesMidnightAndFlappingOnOneDateDoesNotCountAsRecurrence() throws Exception {
        Instant wed = Instant.parse("2026-03-04T23:59:50Z");
        doReturn(wed.minusSeconds(60)).when(clock).instant();
        Instant first = wed.minus(21, ChronoUnit.DAYS);
        run(40, first, 3);
        run(41, first.plusSeconds(5), 3);
        run(42, first.plusSeconds(10), 3);
        assertThat(windows().required("suggestions")).isEmpty();
        run(43, wed.minus(14, ChronoUnit.DAYS), 70);
        run(44, wed.minus(7, ChronoUnit.DAYS).plusSeconds(20), 70);
        JsonNode suggestion = onlySuggestion();
        assertThat(suggestion.at("/window/weekday").asText()).isEqualTo("WEDNESDAY");
        assertThat(suggestion.path("occurrences").asInt()).isEqualTo(3);
        confirm(suggestion);
        run(45, wed.plusSeconds(30), 5); // уже четверг, но окно среды ещё действует
        run(46, wed.plus(1, ChronoUnit.DAYS), 5);
        assertThat(incidents.findByEventId(45)).isEmpty();
        assertThat(incidents.findByEventId(46)).isPresent();
    }

    private JsonNode windows() throws Exception {
        return json.readTree(mvc.perform(admin(get(PATH))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray());
    }

    private JsonNode onlySuggestion() throws Exception {
        JsonNode suggestions = windows().required("suggestions");
        assertThat(suggestions).hasSize(1);
        return suggestions.get(0);
    }

    private void confirm(JsonNode suggestion) throws Exception {
        mvc.perform(admin(post(PATH + "/" + suggestion.required("id").asText() + "/confirm")))
                .andExpect(status().isNoContent());
    }

    private static MockHttpServletRequestBuilder admin(MockHttpServletRequestBuilder request) {
        return request.header("X-Advisor-Token", "ui").header("X-Advisor-Retention-Token", "settings");
    }

    private void run(long id, Instant at, long seconds) throws Exception {
        send(problem(id, "database", "backup", 3, at), ok(id, at.plusSeconds(seconds)));
    }

    private void send(ZabbixEvent... events) throws Exception {
        List<String> lines = new ArrayList<>();
        for (var event : events) lines.add(json.writeValueAsString(event));
        mvc.perform(post("/zabbix/connector/events").header("Authorization", "Bearer connector")
                .contentType("application/x-ndjson").content(String.join("\n", lines))).andExpect(status().isOk());
    }

    private static ZabbixEvent problem(long id, String host, String trigger, int severity, Instant at) {
        return new ZabbixEvent(at.getEpochSecond(), 0, 1, id, null, trigger, severity,
                List.of(new HostRef(host, host)), List.of(), List.of());
    }

    private static ZabbixEvent ok(long id, Instant at) {
        return new ZabbixEvent(at.getEpochSecond(), 0, 0, 1000 + id, id, null, null, null, null, null);
    }

    private static Event event(String id, Instant at, String recoveryId) {
        return new Event(id, 0, 0, "1", at.getEpochSecond(), 0, 0, "", 3, recoveryId, "0", null, null, null);
    }
}
