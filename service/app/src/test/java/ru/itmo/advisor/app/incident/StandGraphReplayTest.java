package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;
import ru.itmo.advisor.zabbix.TokenProvider;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.ValueType;

/** Читает настоящий стенд после e2e_test.py. Скрывает depends_on только в копии каталога. */
@EnabledIfEnvironmentVariable(named = "ADVISOR_GRAPH_STAND", matches = "true")
class StandGraphReplayTest {
    @Test
    void discoversTheObservedCascadeFromZabbixHistoryWithNoConfiguredEdges() {
        String url = "http://localhost:8070";
        var login = ZabbixApi.create(url, TokenProvider.fixed(""));
        String token = login.rpc().callAnonymous("user.login", Map.of("username", "Admin", "password", "zabbix")).asText();
        var api = ZabbixApi.create(url, TokenProvider.fixed(token));

        var payments = api.hostsByName(List.of("payments")).getFirst();
        var item = api.graphLogItems(List.of(payments.hostid()), false, 1).getFirst();
        Instant now = Instant.now();
        Instant asOf = api.latestHistory(ValueType.LOG, List.of(item.itemid()), now.minus(Duration.ofHours(1)), now, 5000)
                .stream().filter(r -> r.value().contains("downstream database responded 500"))
                .map(r -> Instant.ofEpochSecond(r.clock(), r.ns())).max(Instant::compareTo).orElseThrow();

        var catalogs = mock(GraphCatalogRepository.class);
        when(catalogs.record(any(), anyList())).thenAnswer(invocation -> {
            List<HostInfo> hosts = invocation.getArgument(1);
            return new Catalog(asOf, hosts.stream().map(h -> new HostInfo(h.host(), h.name(), List.of(),
                    h.groups(), h.id(), h.addresses())).toList());
        });
        var discovery = new ZabbixGraphDiscovery(api, catalogs, api.rpc().json());
        var source = new ZabbixContextSource(api, new AdvisorProperties(null, null, null, null, null, null), discovery);
        var input = source.discover(source.catalog(asOf, false), asOf, List.of("orders"));
        assertThat(input.spans()).isEmpty();
        var graph = new TagServiceGraphProvider().build(input);
        assertThat(graph.snapshot().edges()).allMatch(e -> e.source() == GraphSnapshot.Source.ADDRESSED_LOG);
        var calls = graph.snapshot().edges().stream().map(e -> e.caller() + "/" + e.target()).toList();
        assertThat(calls).contains("gateway/orders", "orders/payments", "payments/database")
                .isSubsetOf("gateway/orders", "orders/payments", "orders/database", "payments/database");

        var incident = IncidentFixtures.incident(1, "orders", "5xx", asOf.minusSeconds(30));
        var context = source.load(incident, graph, asOf);
        assertThat(context.scope()).containsExactlyInAnyOrder("orders", "gateway", "payments", "database");
        assertThat(context.metrics().stream().map(series -> series.item().host()).distinct())
                .containsExactlyInAnyOrderElementsOf(context.scope());
        System.out.println("Каскад без тегов в истории Zabbix: " + calls + ", хосты разбора: " + context.scope());
    }
}
