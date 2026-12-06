package ru.itmo.advisor.app.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import ru.itmo.advisor.app.coverage.MonitoringCoverage;
import ru.itmo.advisor.app.coverage.MonitoringCoverage.ItemGap;
import ru.itmo.advisor.app.incident.ServiceGraphCache;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Tag;

class CoverageControllerTest {
    private final ZabbixApi zabbix = mock(ZabbixApi.class);
    private final ServiceGraphCache graphs = mock(ServiceGraphCache.class);
    private final CoverageController controller = new CoverageController(zabbix, graphs);

    @Test
    void reportsGapsWithinVisibleHostsIncludingIncomingLinksAndItemsWithTheSameKey() {
        var scope = List.of("1", "2", "3", "4", "5", "6");
        var monitored = List.of("1", "2", "3", "4", "5");
        when(zabbix.monitoredHosts(scope)).thenReturn(List.of(host("1", "gateway"), host("2", "db"),
                host("3", "orders"), host("4", "payments"), host("5", "empty")));
        var logTag = new Tag("component", "logs");
        when(zabbix.coverageItems(monitored)).thenReturn(List.of(
                item("10", "1", "rps", 0, 0), item("11", "1", "errors", 3, 0),
                item("12", "1", "log", 2, 0), item("20", "2", "rps", 0, 0),
                item("21", "2", "text", 4, 0, logTag), item("31", "3", "text", 4, 0),
                item("32", "3", "log", 2, 1), item("33", "3", "binary", 5, 1, logTag),
                item("41", "4", "line", 1, 0, logTag)));
        when(zabbix.monitoredTriggerItemIds(monitored)).thenReturn(Set.of("11", "20"));
        when(graphs.available()).thenReturn(Optional.of(new ServiceGraph(Map.of(
                "gateway", Set.of("db"), "orders", Set.of("orders", "hidden"), "hidden", Set.of("payments")))));

        var report = controller.coverage(scope);

        assertThat(report.hostCount()).isEqualTo(5);
        assertThat(report.metricCount()).isEqualTo(3);
        assertThat(report.metricsWithoutTriggers()).containsExactly(new ItemGap("gateway", "rps", "rps", "10"));
        assertThat(report.hostsWithoutLogs()).containsExactly("empty", "orders");
        assertThat(report.unsupportedItems()).extracting(ItemGap::key).containsExactly("binary", "log");
        assertThat(report.hostsWithoutLinks()).containsExactly("empty", "orders", "payments");
    }

    @Test
    void distinguishesMissingGraphFromAValidGraphWithoutEdges() {
        var ids = List.of("1");
        when(zabbix.monitoredHosts(ids)).thenReturn(List.of(host("1", "gateway")));
        when(graphs.available()).thenReturn(Optional.empty()).thenReturn(Optional.of(ServiceGraph.empty()));
        assertThat(controller.coverage(ids).hostsWithoutLinks()).isNull();
        assertThat(controller.coverage(ids).hostsWithoutLinks()).containsExactly("gateway");
    }

    @Test
    void emptyUserScopeDoesNotQueryTheServiceAccountInventory() {
        assertThat(controller.coverage(List.of())).isEqualTo(MonitoringCoverage.empty());
        verifyNoInteractions(zabbix, graphs);
    }

    @Test
    void failedInventoryReadDoesNotBecomeAnEmptyCoverageReport() {
        var ids = List.of("1");
        when(zabbix.monitoredHosts(ids)).thenReturn(List.of(host("1", "gateway")));
        when(zabbix.monitoredTriggerItemIds(ids)).thenThrow(new ZabbixApiException("trigger.get", null, null));
        assertThatThrownBy(() -> controller.coverage(ids)).isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("502");
    }

    private static HostRef host(String id, String name) {
        return new HostRef(id, name, name);
    }

    private static Item item(String id, String host, String key, int type, int state, Tag... tags) {
        return new Item(id, host, key, key, type, "", List.of(tags), List.of(), null, null, 0, state);
    }
}
