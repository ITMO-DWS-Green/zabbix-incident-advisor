package ru.itmo.advisor.app.tuning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.itmo.advisor.app.api.TriggerTuningController;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.storage.AnalysisLocks;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.TriggerDefinition;
import ru.itmo.advisor.zabbix.model.ValueType;

class TriggerTuningServiceTest {
    private final ZabbixApi api = mock(ZabbixApi.class);
    private final ZabbixWriter writer = mock(ZabbixWriter.class);
    private final IncidentRepository incidents = mock(IncidentRepository.class);
    private final AnalysisLocks locks = mock(AnalysisLocks.class);
    private final AdvisorProperties props = new AdvisorProperties(null, null, null, null, null, null);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final TriggerTuningService tuning = new TriggerTuningService(api, writer, incidents, locks, props, json);

    private TriggerDefinition trigger(String expr, String function, String parameter) {
        var item = new Item("32", "1", "Latency", "latency", 0, "ms", null, null, null, null, 0, 0);
        return new TriggerDefinition("17", "Latency", expr,
                List.of(new TriggerDefinition.Function("42", "32", function, parameter)), List.of(item),
                List.of(new HostRef("1", "app", "App")));
    }

    @Test
    void onlyReplacesANumericLiteralAndRetainsTheOriginalFunctionPeriodAndOperator() {
        assertThat(ThresholdRule.from(trigger("{42} <= 1.5", "avg", "$,1m")).orElseThrow().expression("2.5"))
                .isEqualTo("avg(/app/latency,1m)<=2.5");
        assertThat(ThresholdRule.from(trigger("{42}>{$LIMIT}", "last", "$"))).isEmpty();
        assertThat(ThresholdRule.from(trigger("{42}>80 or {42}<2", "last", "$"))).isEmpty();
        assertThat(ThresholdRule.from(trigger("{43}>80", "last", "$"))).isEmpty();
        assertThat(ThresholdRule.from(trigger("{42}>80", "avg", "$,#3"))).isEmpty();
        assertThat(ThresholdRule.from(trigger("{42}>80", "avg", "$,{$PERIOD}"))).isEmpty();
        assertThat(ThresholdRule.from(trigger("{42}>80", "min", "$,5m"))).isEmpty();
    }

    private UUID history() {
        long clock = 1761382800;
        var alarm = Instant.ofEpochSecond(clock);
        var event = new Event("102", 0, 0, "17", clock, 0, 1, "Latency", 3, null, null, null, null, null);
        when(api.events(List.of("102"))).thenReturn(List.of(event));
        when(api.thresholdTrigger("17")).thenReturn(List.of(trigger("{42}>100", "last", "$")));
        when(api.triggerProblemEvents(eq("17"), anyInt())).thenReturn(List.of(event));
        var deviation = new MetricDeviation("app", "32", "Latency", "ms", 5, 65, alarm.minusSeconds(30), 10);
        var analysis = new AnalysisResult(alarm, List.of("app"), List.of(), List.of(deviation), List.of(), null);
        var id = UUID.randomUUID();
        var incident = new Incident(id, 102, "Latency", 3, List.of(), List.of(), alarm, null, IncidentStatus.OPEN,
                AnalysisStatus.DONE, analysis, null); // stored before episode attribution was introduced
        when(incidents.analyzedByEventIds(List.of(102L))).thenReturn(List.of(incident));
        var rows = new ArrayList<HistoryRecord>();
        for (long offset : List.of(-600L, -550L, -500L, -450L, -400L, -30L, 0L)) {
            String value = offset < -30 ? "5" : offset < 0 ? "65" : "120";
            rows.add(new HistoryRecord("32", clock + offset, 0, value, null, null, null, null));
        }
        when(api.history(eq(ValueType.FLOAT), eq(List.of("32")), any(), eq(alarm), anyInt())).thenReturn(rows);
        when(locks.tryAcquireTrigger("17")).thenReturn(Optional.of(mock(AnalysisLocks.Lease.class)));
        return id;
    }

    @Test
    void previewOfRealEventNeverWritesAndApplyRechecksItsEvidenceAndOnlyWritesTheCalculatedExpression() {
        UUID incident = history();
        var preview = tuning.forEvent("102");
        assertThat(preview.proposal().estimate().incidents().getFirst().incidentId()).isEqualTo(incident);
        assertThat(preview.proposal().estimate().incidents().getFirst().gainSeconds()).isEqualTo(30);
        assertThat(tuning.apply("17", UUID.randomUUID())).isFalse();
        verifyNoInteractions(writer);
        assertThat(tuning.apply("17", preview.version())).isTrue();
        verify(writer).updateTrigger("17", Map.of("expression", "last(/app/latency)>35"));
        when(api.thresholdTrigger("17")).thenReturn(List.of(trigger("{42}>35", "last", "$")));
        assertThat(tuning.apply("17", preview.version())).isFalse();
        verifyNoMoreInteractions(writer);
    }

    @Test
    void missingOrChangedEvidenceCannotWrite() {
        history();
        var preview = tuning.forEvent("102");
        when(api.history(any(), any(), any(), any(), anyInt())).thenReturn(List.of());
        assertThat(tuning.apply("17", preview.version())).isFalse();
        assertThat(tuning.forEvent("102").proposal()).isNull();
        verifyNoInteractions(writer);
    }

    @Test
    void postRequiresExplicitConsentAndScopedCredential() throws Exception {
        var security = new SecurityFilter(props, "", "/unused", "scoped-token", "/unused");
        var mvc = MockMvcBuilders.standaloneSetup(new TriggerTuningController(tuning, security)).build();
        var id = UUID.randomUUID();
        for (String body : List.of("{}", "{\"version\":\"" + id + "\"}", "{\"confirmed\":false,\"version\":\"" + id + "\"}")) {
            mvc.perform(post("/api/trigger-tuning/17/apply").contentType(MediaType.APPLICATION_JSON)
                    .header("X-Advisor-Trigger-Tuning-Token", "scoped-token").content(body)).andExpect(status().isBadRequest());
        }
        mvc.perform(post("/api/trigger-tuning/17/apply").contentType(MediaType.APPLICATION_JSON)
                .content("{\"confirmed\":true,\"version\":\"" + id + "\"}")).andExpect(status().isForbidden());
        verifyNoInteractions(writer, api, locks);
    }
}
