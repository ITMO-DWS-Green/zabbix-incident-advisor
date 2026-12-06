package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.ValueType;

class ZabbixGraphDiscoveryTest {
    private static final Instant END = START.plusSeconds(60);
    private final ZabbixApi api = mock(ZabbixApi.class);
    private final GraphCatalogRepository catalogs = mock(GraphCatalogRepository.class);
    private final ZabbixGraphDiscovery discovery = new ZabbixGraphDiscovery(api, catalogs, new ObjectMapper());
    private final ZabbixContextSource source = new ZabbixContextSource(api,
            new AdvisorProperties(null, null, null, null, null, null), discovery);
    private final TagServiceGraphProvider provider = new TagServiceGraphProvider();
    private final List<Host> hosts = List.of(host("1", "gateway"), host("2", "orders"), host("3", "payments"),
            host("4", "database"), host("5", "unrelated"));

    @Test
    void taglessStandFindsAllFourRecordedCallsBeforeLoadingOnlyReachableServices() {
        when(api.hosts()).thenReturn(hosts);
        when(catalogs.record(eq(END), anyList())).thenAnswer(i -> new Catalog(END, i.getArgument(1)));
        List<Item> logs = hosts.stream().map(h -> item(h, ValueType.LOG)).toList();
        when(api.graphLogItems(any(), eq(false), anyInt())).thenReturn(logs);
        Map<String, List<String>> lines = Map.of(
                "1", List.of("Failed to read order 7: downstream orders responded 502"),
                "2", List.of("Failed to create order 8: downstream payments timed out",
                        "Failed to read order 9: downstream database responded 500"),
                "3", List.of("Failed to read order 7: downstream database unreachable (connect timed out)"),
                "4", List.of("Unhandled exception while processing GET /api/orders/7: Deadlock detected"),
                "5", List.of("Order 7 read took longer than expected"));
        when(api.latestHistory(eq(ValueType.LOG), any(), any(), eq(END), anyInt())).thenAnswer(i -> {
            Collection<String> requested = i.getArgument(1);
            String id = requested.iterator().next();
            return lines.get(id).stream().map(line -> row(id, END.minusSeconds(1), line)).toList();
        });
        var graph = provider.build(source.discover(source.catalog(END, false), END, List.of("gateway")));
        assertThat(graph.snapshot().edges()).extracting(e -> e.caller() + "/" + e.target())
                .containsExactlyInAnyOrder("gateway/orders", "orders/payments", "orders/database", "payments/database");
        assertThat(graph.snapshot().edges()).allMatch(e -> e.source() == GraphSnapshot.Source.ADDRESSED_LOG);
        var reachable = hosts.subList(0, 4);
        when(api.hostsByName(any())).thenAnswer(i -> {
            Collection<?> scope = i.getArgument(0);
            assertThat(scope.stream().map(Object::toString).toList())
                    .containsExactlyInAnyOrder("gateway", "orders", "payments", "database");
            return reachable;
        });
        List<Item> items = new ArrayList<>();
        for (Host host : reachable) {
            items.add(item(host, ValueType.LOG));
            items.add(item(host, ValueType.FLOAT));
        }
        when(api.items(List.of("1", "2", "3", "4"))).thenReturn(items);
        when(api.history(eq(ValueType.FLOAT), any(), any(), any(), anyInt())).thenReturn(reachable.stream()
                .map(h -> row("m" + h.hostid(), END.minusSeconds(2), "1.0")).toList());
        var context = source.load(incident(1, "gateway", "5xx", START), graph, END);
        assertThat(context.scope()).containsExactlyInAnyOrder("gateway", "orders", "payments", "database");
        assertThat(context.metrics()).allSatisfy(m -> assertThat(m.points()).isNotEmpty());
        assertThat(context.metrics().stream().map(MetricSeries::item).map(i -> i.host()))
                .containsExactlyInAnyOrderElementsOf(context.scope());
        assertThat(context.logs().stream().map(LogSeries::item).map(i -> i.host()))
                .containsExactlyInAnyOrderElementsOf(context.scope());
    }

    @Test
    void episodeSlicesRecoverBothAddressedEdgesAfterRecoveryNoiseEvictsThem() {
        var catalog = new Catalog(START, List.of(info("1", "api"), info("2", "jobs"), info("3", "store"), info("4", "other")));
        when(api.graphLogItems(any(), eq(false), anyInt())).thenReturn(List.of(
                item(host("1", "api"), ValueType.LOG), item(host("2", "jobs"), ValueType.LOG)));
        when(api.latestHistory(eq(ValueType.LOG), any(), any(), any(), anyInt())).thenAnswer(i -> {
            List<String> ids = i.getArgument(1);
            String id = ids.getFirst();
            Instant from = i.getArgument(2), to = i.getArgument(3);
            int limit = i.getArgument(4);
            var input = new ArrayList<HistoryRecord>();
            input.add(row(id, START, "ERROR downstream store responded 503"));
            for (int n = 0; n < 180; n++) input.add(row(id, END.minusSeconds(10).plusMillis(n), "INFO working"));
            input.add(row(id, END.plusNanos(1), "ERROR downstream other responded 503"));
            return input.stream().filter(r -> r.clock() >= from.getEpochSecond() && r.clock() <= to.getEpochSecond())
                    .toList().reversed().stream().limit(limit).toList().reversed();
        });
        var graph = provider.build(discovery.discover(catalog, END, List.of("api", "jobs"), List.of(START)));
        assertThat(graph.snapshot().edges()).extracting(e -> e.caller() + "/" + e.target())
                .containsExactly("api/store", "jobs/store");
        assertThat(graph.snapshot().edges()).allMatch(e -> e.source() == GraphSnapshot.Source.ADDRESSED_LOG);
    }

    @Test
    void readsJsonClientAndSpansAndExcludesFutureRowsEvenInTheCutoffSecond() {
        var catalog = new Catalog(START, List.of(info("1", "api"), info("2", "orders"), info("3", "db")));
        when(catalogs.at(END)).thenReturn(Optional.of(catalog));
        when(api.graphLogItems(any(), eq(true), anyInt())).thenReturn(List.of(
                item(host("1", "api"), ValueType.TEXT), item(host("2", "orders"), ValueType.TEXT)));
        when(api.latestHistory(eq(ValueType.TEXT), eq(List.of("1")), any(), eq(END), anyInt())).thenReturn(List.of(
                row("1", START, "{\"traceId\":\"t\",\"spanId\":\"p\"}"),
                row("1", END.plusNanos(1), "{\"event\":\"client.call\",\"peer.service\":\"db\"}")));
        when(api.latestHistory(eq(ValueType.TEXT), eq(List.of("2")), any(), eq(END), anyInt())).thenReturn(List.of(
                row("2", START, "{\"traceId\":\"t\",\"spanId\":\"c\",\"parentSpanId\":\"p\"}"),
                row("2", START, "{\"span.kind\":\"CLIENT\",\"server.address\":\"db:8080\"}"),
                row("2", START, "{\"span.kind\":\"SERVER\",\"server.address\":\"api\"}"),
                row("2", START, "{\"service.name\":\"db\",\"downstream.service\":\"api\"}")));
        var graph = provider.build(source.discover(source.catalog(END, true), END, List.of("api")));
        assertThat(graph.dependencies("api")).containsExactly("orders");
        assertThat(graph.dependencies("orders")).containsExactly("db");
        assertThat(graph.snapshot().edges()).extracting(GraphSnapshot.Edge::source)
                .containsExactlyInAnyOrder(GraphSnapshot.Source.PARENT_SPAN, GraphSnapshot.Source.ADDRESSED_LOG);
        verify(api, never()).hosts();
    }

    @Test
    void missingCatalogLeavesLocalMetricsAndLogsAvailable() {
        when(api.hosts()).thenThrow(new ZabbixApiException("denied", -1, null));
        Host local = hosts.getFirst();
        when(api.hostsByName(any())).thenReturn(List.of(local));
        when(api.items(any())).thenReturn(List.of(item(local, ValueType.LOG), item(local, ValueType.FLOAT)));
        when(api.history(eq(ValueType.FLOAT), any(), any(), any(), anyInt())).thenReturn(List.of(row("m1", START, "3")));
        when(api.latestHistory(eq(ValueType.LOG), any(), any(), any(), anyInt())).thenReturn(List.of(row("1", START, "ERROR")));
        var graph = provider.build(source.discover(source.catalog(END, false), END, List.of("gateway")));
        var context = source.load(incident(1, "gateway", "5xx", START), graph, END);
        assertThat(graph.snapshot().availability()).isEqualTo(GraphSnapshot.Availability.UNAVAILABLE);
        assertThat(graph.snapshot().limitations()).anyMatch(s -> s.contains("каталога"));
        assertThat(context.scope()).containsExactly("gateway");
        assertThat(context.metricsOf("gateway")).hasSize(1);
        assertThat(context.logsOf("gateway")).hasSize(1);
    }

    @Test
    void truncationIsVisibleAndIncidentHostIsSearchedEvenOutsideTheFirstPage() {
        List<HostInfo> many = java.util.stream.IntStream.range(0, 50)
                .mapToObj(i -> info("" + i, "host-" + i)).toList();
        var input = source.discover(new Catalog(START, many), END, List.of("host-49"));
        verify(api).graphLogItems(argThat(ids -> ids.size() == ZabbixGraphDiscovery.MAX_HOSTS && ids.contains("49")),
                eq(false), eq(ZabbixGraphDiscovery.MAX_ITEMS_PER_TYPE + 1));
        assertThat(input.limitations()).anyMatch(s -> s.contains("32 хостами"));
    }

    private static Host host(String id, String name) {
        return new Host(id, name, name, List.of(), List.of());
    }

    private static HostInfo info(String id, String name) {
        return new HostInfo(name, name, List.of(), List.of(), id, List.of());
    }

    private static Item item(Host h, ValueType type) {
        String id = type == ValueType.FLOAT ? "m" + h.hostid() : h.hostid();
        return new Item(id, h.hostid(), id, id, type.code(), "", List.of(),
                List.of(new ru.itmo.advisor.zabbix.model.HostRef(h.hostid(), h.host(), h.name())), null, null, 0, 0);
    }

    private static HistoryRecord row(String id, Instant time, String value) {
        return new HistoryRecord(id, time.getEpochSecond(), time.getNano(), value, null, null, null, null);
    }
}
