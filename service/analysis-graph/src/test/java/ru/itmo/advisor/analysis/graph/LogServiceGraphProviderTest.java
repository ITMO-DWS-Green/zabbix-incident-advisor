package ru.itmo.advisor.analysis.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.host;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.logSeries;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.standLogLine;

import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;

/** #14: рёбра восстанавливаются из логов, направление задаётся владельцем лога, ложных рёбер нет. */
class LogServiceGraphProviderTest {

    private final LogServiceGraphProvider provider = new LogServiceGraphProvider(new TagServiceGraphProvider());

    @Test
    void recoversEdgeFromLogsWithCallerAsDependent() {
        List<HostInfo> hosts = List.of(host("orders"), host("database"));
        List<LogSeries> logs = List.of(logSeries("orders", List.of(
                standLogLine(START, "orders", "ERROR", "", "r.i.t.shop.OrderController",
                        "connection refused to database:5432"))));

        ServiceGraph graph = provider.build(hosts, logs);

        assertThat(graph.dependencies("orders")).containsExactly("database");
        assertThat(graph.dependencies("database")).isEmpty();
        assertThat(graph.dependents("database")).containsExactly("orders");
    }

    @Test
    void benignMentionDoesNotCreateEdge() {
        List<HostInfo> hosts = List.of(host("orders"), host("database"));
        // Строка упоминает имя, но без признака отказа связи — это не зависимость.
        List<LogSeries> logs = List.of(logSeries("orders", List.of(
                standLogLine(START, "orders", "INFO", "", "r.i.t.shop.OrderController",
                        "database record read ok"))));

        ServiceGraph graph = provider.build(hosts, logs);

        assertThat(graph.dependencies("orders")).isEmpty();
        assertThat(graph.dependencies("database")).isEmpty();
    }

    @Test
    void ignoresInboundRequestsAndHostnamesOutsideTheFailedEndpoint() {
        var targets = new LogServiceGraphProvider.Targets(List.of(host("orders"), host("payments"), host("database")));

        assertThat(targets.peer("database", "request /orders/42 timed out")).isNull();
        assertThat(targets.peer("database", "connection refused from orders")).isNull();
        assertThat(targets.peer("database", "orders client: connection refused to database:5432")).isNull();
        assertThat(targets.peer("database", "failed to connect to orders.example.net")).isNull();
        assertThat(targets.peer("payments", "request /orders/42: failed to connect to http://DATABASE:5432/path"))
                .isEqualTo("database");
        assertThat(targets.peer("payments", "failed to connect to orders; connection refused to database")).isNull();
    }

    @Test
    void ambiguousHostNameYieldsNoEdge() {
        List<HostInfo> hosts = List.of(host("orders"), host("web"));
        // «web» — общее слово: по нему нельзя уверенно привязать ребро, поэтому честно — без ребра.
        List<LogSeries> logs = List.of(logSeries("orders", List.of(
                standLogLine(START, "orders", "ERROR", "", "r.i.t.shop.OrderController",
                        "connection refused to web"))));

        ServiceGraph graph = provider.build(hosts, logs);

        assertThat(graph.dependencies("orders")).isEmpty();
        assertThat(graph.dependencies("web")).isEmpty();
    }

    @Test
    void keepsTagEdgesAndAddsLogEdges() {
        List<HostInfo> hosts = List.of(host("gateway", "orders"), host("orders"), host("database"));
        // Тег даёт gateway → orders; лог даёт orders → database.
        List<LogSeries> logs = List.of(logSeries("orders", List.of(
                standLogLine(START, "orders", "ERROR", "", "r.i.t.shop.OrderController",
                        "unable to connect to database"))));

        ServiceGraph graph = provider.build(hosts, logs);

        assertThat(graph.dependencies("gateway")).containsExactly("orders");
        assertThat(graph.dependencies("orders")).containsExactly("database");
        assertThat(graph.dependencies("database")).isEmpty();
    }

    @Test
    void withoutLogsDelegatesToTags() {
        List<HostInfo> hosts = List.of(host("gateway", "orders"), host("orders", "database"), host("database"));

        ServiceGraph graph = provider.build(hosts);

        assertThat(graph.dependencies("gateway")).containsExactly("orders");
        assertThat(graph.dependencies("orders")).containsExactly("database");
    }
}
