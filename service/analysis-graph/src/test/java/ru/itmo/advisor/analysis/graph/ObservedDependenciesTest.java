package ru.itmo.advisor.analysis.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.host;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.GraphSnapshot.Edge;
import ru.itmo.advisor.domain.model.GraphSnapshot.Reason;
import ru.itmo.advisor.domain.model.GraphSnapshot.Source;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.*;

class ObservedDependenciesTest {
    private static final Instant AT = Instant.parse("2026-10-29T12:00:00Z");
    private final TagServiceGraphProvider provider = new TagServiceGraphProvider();

    @Test
    void manualStandDirectionsAreExactIncludingTheCommaSeparatedList() {
        var hosts = List.of(host("gateway", "orders"), host("orders", "payments", "database"),
                host("payments", "database"), host("database"));
        var graph = provider.build(input(hosts, List.of(), List.of()));
        assertThat(graph.snapshot().edges()).extracting(e -> e.caller() + "/" + e.target())
                .containsExactlyInAnyOrder("gateway/orders", "orders/payments", "orders/database", "payments/database");
        assertThat(graph.snapshot().edges()).allSatisfy(e -> {
            assertThat(e.source()).isEqualTo(Source.HOST_TAG);
            assertThat(e.observedAt()).isEqualTo(AT.minusSeconds(60));
            assertThat(e.evidence()).isEqualTo("depends_on=" + e.target());
        });
    }

    @Test
    void linksOnlyMatchingParentAndChildInTheSameTraceAcrossServices() {
        var hosts = List.of(host("api"), host("db"), host("peer"));
        var spans = List.of(span("db", "t", "c", "p", -2), span("peer", "t", "s", null, -3),
                span("api", "t", "p", null, -1), span("peer", "other", "x", "p", 0));
        var graph = provider.build(input(hosts, List.of(), spans));
        assertThat(graph.snapshot().edges()).singleElement().satisfies(e -> {
            assertThat(e.caller()).isEqualTo("api");
            assertThat(e.target()).isEqualTo("db");
            assertThat(e.source()).isEqualTo(Source.PARENT_SPAN);
            assertThat(e.observedAt()).isEqualTo(AT.minusSeconds(1));
            assertThat(e.evidence()).contains("p → c");
        });
        assertThat(graph.neighbourhood("peer", 2)).containsExactly("peer");
    }

    @Test
    void duplicateSpanIdWithDifferentOwnersDoesNotChooseAParent() {
        var spans = List.of(span("a", "t", "p", null, -3), span("b", "t", "p", null, -2),
                span("c", "t", "child", "p", -1));
        var graph = provider.build(input(List.of(host("a"), host("b"), host("c")), List.of(), spans));
        assertThat(graph.snapshot().edges()).isEmpty();
        assertThat(graph.snapshot().findings()).extracting(GraphSnapshot.Finding::reason).contains(Reason.AMBIGUOUS_SPAN);
    }

    @Test
    void ambiguousLoadBalancerAndUnknownAddressStayOutOfScope() {
        var aliases = List.of(new Tag("service_alias", "pool.local"));
        var hosts = List.of(host("api"), new HostInfo("one", "one", aliases, List.of(), "1", List.of("10.0.0.1")),
                new HostInfo("two", "two", aliases, List.of(), "2", List.of("2001:db8::2")));
        var calls = List.of(call("api", "https://pool.local:443/path", -1), call("api", "absent", -2),
                call("api", "[2001:db8::2]:443", -3), call("api", "10.0.0.1:8080", -4));
        var graph = provider.build(input(hosts, calls, List.of()));
        assertThat(graph.dependencies("api")).containsExactlyInAnyOrder("one", "two");
        assertThat(graph.snapshot().findings()).extracting(GraphSnapshot.Finding::reason)
                .containsExactlyInAnyOrder(Reason.UNKNOWN_TARGET, Reason.AMBIGUOUS_TARGET);
        assertThat(graph.snapshot().findings()).filteredOn(f -> f.reason() == Reason.AMBIGUOUS_TARGET)
                .singleElement().satisfies(f -> assertThat(f.evidence()).contains("one, two"));
    }

    @Test
    void declaredTargetsTakePriorityAndConflictsKeepTheirEvidence() {
        var calls = List.of(call("a", "b", -1), call("a", "other", 0), call("b", "a", -2));
        var graph = provider.build(input(List.of(host("a", "b"), host("b"), host("other")), calls, List.of()));
        assertThat(graph.snapshot().edges()).extracting(Edge::source).containsExactly(Source.HOST_TAG);
        assertThat(graph.snapshot().findings()).hasSize(2).allSatisfy(f -> {
            assertThat(f.reason()).isEqualTo(Reason.TAG_CONFLICT);
            assertThat(f.evidence()).contains("item");
        });
        assertThat(graph.neighbourhood("other", 2)).containsExactly("other");
    }

    @Test
    void aFreshPairOfOppositeCallsCanFormACycle() {
        var graph = provider.build(input(List.of(host("a"), host("b")), List.of(call("a", "b", -1),
                call("b", "a", 0)), List.of()));
        assertThat(graph.dependencies("a")).containsExactly("b");
        assertThat(graph.dependencies("b")).containsExactly("a");
        assertThat(graph.neighbourhood("a", 10)).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void removedTagsExpiredCallsAndFutureObservationsDoNotSurviveRebuild() {
        var hosts = List.of(host("a"), host("b"));
        assertThat(provider.build(input(List.of(host("a", "b"), host("b")), List.of(), List.of()))
                .dependencies("a")).containsExactly("b");
        assertThat(provider.build(input(hosts, List.of(call("a", "b", -901), call("a", "b", 1)), List.of()))
                .snapshot().edges()).isEmpty();
        var futureCatalog = new Catalog(AT.plusSeconds(5), List.of(host("a", "b"), host("b")));
        assertThat(provider.build(new Input(AT, futureCatalog, List.of(), List.of(), List.of()))
                .dependencies("a")).isEmpty();
    }

    @Test
    void repeatedMetricCoincidenceGivesOnlyAnUndirectedCandidate() {
        var graph = provider.build(input(List.of(host("a"), host("b")), List.of(), List.of()));
        var snapshot = provider.withMetricCandidates(graph, List.of(deviation("a", -5), deviation("b", -2),
                deviation("a", -3), deviation("b", -1000)));
        assertThat(snapshot.edges()).isEmpty();
        assertThat(snapshot.findings()).singleElement().satisfies(f -> {
            assertThat(f.source()).isEqualTo(Source.METRIC_COINCIDENCE);
            assertThat(f.reason()).isEqualTo(Reason.COINCIDENCE);
            assertThat(Set.of(f.host(), f.target())).containsExactlyInAnyOrder("a", "b");
        });
        assertThat(graph.neighbourhood("a", 2)).containsExactly("a");
    }

    private static Input input(List<HostInfo> hosts, List<Call> calls, List<Span> spans) {
        return new Input(AT, new Catalog(AT.minusSeconds(60), hosts), calls, spans, List.of());
    }

    private static Call call(String caller, String target, int offset) {
        return new Call(caller, target, AT.plusSeconds(offset), caller + "-log");
    }

    private static Span span(String host, String trace, String id, String parent, int offset) {
        return new Span(host, trace, id, parent, AT.plusSeconds(offset), host + "-log");
    }

    private static MetricDeviation deviation(String host, int offset) {
        return new MetricDeviation(host, host + "-metric", "errors", "", 0, 5, AT.plusSeconds(offset), 5);
    }
}
