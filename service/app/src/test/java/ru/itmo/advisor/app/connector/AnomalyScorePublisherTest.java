package ru.itmo.advisor.app.connector;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor.Score;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.PushResult;
import ru.itmo.advisor.zabbix.model.PushValue;

class AnomalyScorePublisherTest {
    @Test
    void sendsWindowTimeAndAcknowledgesOnlyAcceptedEntries() {
        var processor = mock(ServiceAnomalyProcessor.class);
        var api = mock(ZabbixApi.class);
        var a = new Score("orders", 100, 4.5);
        var b = new Score("database", 105, 0);
        when(processor.ready()).thenReturn(List.of(a, b));
        var values = List.of(new PushValue(null, "orders", "advisor.anomaly.score", "4.5", 100L, 0),
                new PushValue(null, "database", "advisor.anomaly.score", "0.0", 105L, 0));
        when(api.push(values)).thenReturn(new PushResult("success", List.of(
                new PushResult.Entry("81", null), new PushResult.Entry("82", "Item is disabled."))));
        new AnomalyScorePublisher(processor, api).publish();
        verify(processor).acknowledge(a);
        verify(processor, never()).acknowledge(b);
    }
}
