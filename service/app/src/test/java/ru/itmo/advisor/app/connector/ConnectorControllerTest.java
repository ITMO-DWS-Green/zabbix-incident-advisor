package ru.itmo.advisor.app.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.app.incident.IncidentService;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;

class ConnectorControllerTest {
    private final IncidentService incidents = mock(IncidentService.class);
    private final AdvisorMetrics metrics = new AdvisorMetrics(new SimpleMeterRegistry());
    private final ConnectorController controller = new ConnectorController(
            new NdjsonParser(new ObjectMapper()), incidents, List.of(), Runnable::run,
            Clock.fixed(Instant.ofEpochSecond(100), ZoneOffset.UTC), metrics);

    @Test
    void measuresAcceptedEventsIncludingClockSkewAndSkipsMalformedLines() {
        controller.events("""
                {"clock":97,"ns":500000000,"eventid":1,"value":1}
                broken
                {"clock":101,"eventid":2,"value":0,"p_eventid":1}
                """);

        assertThat(metrics.snapshot().events()).isEqualTo(2);
        assertThat(metrics.snapshot().connectorMaxSeconds()).isEqualTo(2.5);
    }

    @Test
    void failedBatchDoesNotCountAsDelivered() {
        doThrow(new IllegalStateException()).when(incidents).onEvents(anyList());
        assertThatThrownBy(() -> controller.events("{\"clock\":97}")).isInstanceOf(IllegalStateException.class);
        assertThat(metrics.snapshot().events()).isZero();
    }
}
