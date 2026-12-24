package ru.itmo.advisor.app.incident;

import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;
import ru.itmo.advisor.zabbix.model.ProblemUpdate;

class SymptomWriteTest {
    private final ZabbixApi api = mock(ZabbixApi.class);
    private final ZabbixWriterImpl writer = new ZabbixWriterImpl(api);

    private Event event(String id, String recovery, String cause, int action) {
        return new Event(id, 0, 0, "1", 1, 0, 1, "", 4, recovery, cause, List.of(), List.of(),
                List.of(new Event.Acknowledge("1", "1", 1, "", action)));
    }

    @Test
    void rechecksBothIdsIncludingPendingAndAppliedChanges() {
        var cause = event("1", "0", "0", 0);
        var symptom = event("2", "0", "0", ProblemUpdate.MESSAGE);
        when(api.events(List.of("2", "1")))
                .thenReturn(List.of(cause, symptom))
                .thenReturn(List.of(cause, event("2", "0", "0", ProblemUpdate.RANK_TO_SYMPTOM)))
                .thenReturn(List.of(cause, event("2", "0", "1", 0)))
                .thenReturn(List.of(cause, event("2", "0", "3", 0)))
                .thenReturn(List.of(event("1", "4", "0", 0), symptom))
                .thenReturn(List.of(cause, event("2", "5", "0", 0)))
                .thenReturn(List.of(event("1", "0", "3", 0), symptom))
                .thenReturn(List.of(symptom));
        for (int i = 0; i < 8; i++) writer.markSymptom(2, 1);
        verify(api, times(8)).events(List.of("2", "1"));
        verify(api).markSymptom("2", "1");
    }
}
