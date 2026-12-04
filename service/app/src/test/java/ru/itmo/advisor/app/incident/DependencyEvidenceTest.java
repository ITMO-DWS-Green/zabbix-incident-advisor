package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.logSeries;

import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.*;

class DependencyEvidenceTest {
    private static final String FAILURE = "ERROR downstream db.internal unreachable";
    private static final HostInfo DB = new HostInfo("database", "Database", List.of(new Tag("service_alias", "db.internal")), List.of());
    private static final HostInfo ORDERS = caller("orders");
    private static final HostInfo PAYMENTS = caller("payments");

    @Test
    void twoClientsWithMissingDatabaseTelemetryGiveWeakerHypothesisThanDirectMetric() {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 200), series("payments", FAILURE, 1));
        var indirect = replay.rank(List.of()).getFirst();
        assertThat(indirect.host()).isEqualTo("database");
        assertThat(indirect.hypothesis().location()).isEqualTo(Suspect.Location.SERVICE);
        assertThat(indirect.hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.NO_DATA);
        assertThat(indirect.reasons()).anySatisfy(r -> assertThat(r).contains("orders", "payments"));
        assertThat(indirect.hypothesis().alternatives()).contains("Общий прокси");
        assertThat(replay.calls()).hasSize(2).allMatch(CallObservation::independentEdge);

        var direct = replay.rank(List.of(new MetricDeviation("database", "m", "Latency", "ms",
                10, 300, START, 15))).getFirst();
        assertThat(direct.host()).isEqualTo("database");
        assertThat(direct.hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.DIRECT_SIGNAL);
        assertThat(direct.score()).isGreaterThan(indirect.score());
    }

    @Test
    void concurrentSuccessSeparatesClientPathFromDatabaseFailure() {
        var result = replay(List.of(DB, ORDERS, PAYMENTS), List.of(), series("orders", FAILURE, 50),
                series("payments", "INFO downstream db.internal responded 200", 1));
        assertThat(result.rank(List.of()).getFirst().hypothesis().location()).isEqualTo(Suspect.Location.PATH);
        assertThat(result.rank(List.of())).noneMatch(s -> s.host().equals("database"));
        assertThat(result.calls()).anyMatch(c -> c.caller().equals("payments") && c.kind() == CallObservation.Kind.SUCCESS);
    }

    @Test
    void addressAliasesRemainAmbiguousEvenWithConfiguredEdge() {
        var other = new HostInfo("replica", "Replica", List.of(new Tag("service_alias", "db.internal")), List.of());
        var result = replay(List.of(DB, other, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 1), series("payments", FAILURE, 1));
        assertThat(result.calls()).allSatisfy(c -> assertThat(c.targets()).extracting(CallObservation.Target::host)
                .containsExactly("database", "replica"));
        assertThat(result.rank(List.of())).allMatch(s -> s.hypothesis().location() == Suspect.Location.INSUFFICIENT_DATA);
    }

    @Test
    void repeatedDeliveryAndTheEdgeCreatedByTheSameLogDoNotCountAsIndependentClients() {
        var orders = new HostInfo("orders", "orders", List.of(), List.of());
        var result = replay(List.of(DB, orders), List.of(new Call("orders", "db.internal", START, "orders-log")),
                series("orders", FAILURE, 200));
        assertThat(result.calls()).singleElement().satisfies(c -> {
            assertThat(c.independentEdge()).isFalse();
            assertThat(c.firstSeen()).isEqualTo(c.lastSeen());
        });
        assertThat(result.rank(List.of())).noneMatch(s -> s.host().equals("database"));
    }

    @Test
    void localTimeoutAndClientErrorCannotImplicateDatabase() {
        var result = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", "ERROR timeout traceId=123", 1),
                series("payments", "ERROR downstream db.internal responded 400", 1));
        assertThat(result.calls()).singleElement().satisfies(c -> assertThat(c.kind()).isEqualTo(CallObservation.Kind.CLIENT_ERROR));
        assertThat(result.rank(List.of())).noneMatch(s -> s.host().equals("database"));
        var empty = replay(List.of(DB, ORDERS, PAYMENTS), List.of());
        assertThat(empty.calls()).isEmpty();
        assertThat(empty.rank(List.of())).singleElement().satisfies(s -> assertThat(s.score()).isEqualTo(0.1));
    }

    @Test
    void failuresSeparatedInTimeDontCountAsOneOutage() {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(), series("orders", FAILURE, 1),
                logSeries("payments", List.of(new LogSeries.Line(START.minusSeconds(150), FAILURE, null, null))));
        assertThat(replay.calls()).hasSize(2);
        assertThat(replay.rank(List.of())).noneMatch(s -> s.host().equals("database"));
    }

    @Test
    void resultJsonCarriesReasonsObserversAndResolutionSources() throws Exception {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 1), series("payments", FAILURE, 1));
        var result = new AnalysisResult(START, replay.context.scope(), replay.rank(List.of()), List.of(), List.of(),
                null, START, replay.context.graph().snapshot(), null, replay.calls());
        var json = new ObjectMapper().findAndRegisterModules();
        var publicResult = json.readTree(json.writeValueAsBytes(result));
        assertThat(publicResult.at("/suspects/0/hypothesis/location").asText()).isEqualTo("SERVICE");
        assertThat(publicResult.at("/suspects/0/reasons/0").asText()).contains("orders", "payments");
        assertThat(publicResult.at("/callObservations/0/targets/0/sources/0").asText()).isEqualTo("service_alias");
        assertThat(json.treeToValue(publicResult, AnalysisResult.class)).isEqualTo(result);
    }

    private static HostInfo caller(String host) {
        return new HostInfo(host, host, List.of(new Tag("depends_on", "database")), List.of());
    }

    private static LogSeries series(String host, String text, int copies) {
        var line = new LogSeries.Line(START, text, null, null);
        return logSeries(host, java.util.Collections.nCopies(copies, line));
    }

    private static Replay replay(List<HostInfo> hosts, List<Call> edges, LogSeries... streams) {
        var catalog = new Catalog(WINDOW.from(), hosts);
        var graph = new TagServiceGraphProvider().build(new Input(WINDOW.to(), catalog, edges, List.of(), List.of()));
        var context = new IncidentContext(incident(5, "orders", "5xx", START), WINDOW, graph,
                hosts.stream().map(HostInfo::host).toList(), List.of(), List.of(streams));
        return new Replay(context, catalog);
    }

    private record Replay(IncidentContext context, Catalog catalog) {
        List<CallObservation> calls() {
            return DependencyEvidence.observe(context, catalog, new PatternLogEvidenceExtractor().extract(context));
        }

        List<Suspect> rank(List<MetricDeviation> deviations) {
            var logs = new PatternLogEvidenceExtractor().extract(context);
            var direct = new GraphEvidenceRanker().rank(context, deviations, logs);
            return DependencyEvidence.localize(context, deviations, logs, calls(), direct);
        }
    }
}
