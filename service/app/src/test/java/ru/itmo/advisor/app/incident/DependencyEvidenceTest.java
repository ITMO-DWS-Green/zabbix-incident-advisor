package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.logSeries;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.sustainedChange;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.*;

class DependencyEvidenceTest {
    private static final String FAILURE = "ERROR downstream db.internal unreachable";
    private static final HostInfo DB = new HostInfo("database", "Database", List.of(new Tag("service_alias", "db.internal")), List.of());
    private static final HostInfo ORDERS = caller("orders");
    private static final HostInfo PAYMENTS = caller("payments");

    @Test
    void twoClientsWithMissingDatabaseTelemetryGiveWeakerHypothesisThanDirectMetric() {
        var databaseLatency = sustainedChange("database", "Latency", WINDOW, START, 10, 300);
        var withTelemetry = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 200), series("payments", FAILURE, 1),
                series("database", "ERROR Pool exhausted", 1));
        var full = withTelemetry.withTelemetry(List.of(databaseLatency), withTelemetry.context.logs());
        var replay = full.withTelemetry(List.of(), full.context.logs().stream()
                .filter(s -> !s.item().host().equals("database")).toList());
        var indirect = replay.rank().getFirst();
        assertThat(indirect.host()).isEqualTo("database");
        assertThat(indirect.hypothesis().location()).isEqualTo(Suspect.Location.SERVICE);
        assertThat(indirect.hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.NO_DATA);
        assertThat(indirect.reasons()).anySatisfy(r -> assertThat(r).contains("orders", "payments"));
        assertThat(indirect.hypothesis().alternatives()).contains("Общий прокси");
        assertThat(replay.calls()).hasSize(2).allMatch(CallObservation::independentEdge);

        var direct = full.rank().getFirst();
        assertThat(direct.host()).isEqualTo("database");
        assertThat(direct.hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.DIRECT_SIGNAL);
        assertThat(direct.score()).isGreaterThan(indirect.score());
        assertThat(direct.reasons()).anyMatch(r -> r.contains("Latency")).noneMatch(r -> r.contains("нет метрик"));
        assertThat(indirect.reasons()).anyMatch(r -> r.contains("нет метрик и логов database"));
    }

    @Test
    void concurrentSuccessSeparatesClientPathFromDatabaseFailure() {
        var result = replay(List.of(DB, ORDERS, PAYMENTS), List.of(), series("orders", FAILURE, 50),
                series("payments", "INFO downstream db.internal responded 200", 1));
        assertThat(result.rank().getFirst().hypothesis().location()).isEqualTo(Suspect.Location.PATH);
        assertThat(result.rank()).noneMatch(s -> s.host().equals("database"));
        assertThat(result.calls()).anyMatch(c -> c.caller().equals("payments") && c.kind() == CallObservation.Kind.SUCCESS);
    }

    @Test
    void successfulSecondCallerKeepsConcurrentServerErrorsOnThePath() {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", "ERROR downstream db.internal responded 503", 20),
                series("payments", "INFO downstream db.internal responded 200", 1));
        var latency = new MetricSeries(new MonitoredItem("lat", "orders", "Latency", "request.time", 0, "ms", List.of()),
                sustainedChange("orders", "Latency", WINDOW, START, 10, 300).points());
        assertThat(replay.withTelemetry(List.of(latency), replay.context.logs()).rank())
                .noneMatch(s -> s.host().equals("database"))
                .anyMatch(s -> s.hypothesis() != null && s.hypothesis().location() == Suspect.Location.PATH);
    }

    @Test
    void laterLatencyDoesNotCorroborateAnEarlierDownstreamFailure() {
        var replay = replay(List.of(DB, ORDERS), List.of(), series("orders", "ERROR downstream db.internal responded 503", 20));
        var latency = new MetricSeries(new MonitoredItem("lat", "orders", "Latency", "request.time", 0, "ms", List.of()),
                sustainedChange("orders", "Latency", WINDOW, START.plusSeconds(180), 10, 300).points());
        assertThat(replay.withTelemetry(List.of(latency), replay.context.logs()).rank())
                .noneMatch(s -> s.host().equals("database"));
    }

    @Test
    void shortCleanBaselineNeedsTwoIndependentClients() {
        var clients = List.of(DB, ORDERS, PAYMENTS);
        var first = shortBaseline("orders");
        var second = shortBaseline("payments");
        var single = replay(clients, List.of(), first);
        assertThat(single.calls()).singleElement()
                .satisfies(c -> assertThat(c.quality()).isEqualTo(CallObservation.Quality.EXPLICIT_FAILURE));
        assertThat(single.rank()).noneMatch(s -> s.host().equals("database"));

        var pair = replay(clients, List.of(), first, second);
        assertThat(pair.rank().getFirst()).satisfies(s -> {
            assertThat(s.host()).isEqualTo("database");
            assertThat(s.hypothesis().telemetry()).isEqualTo(Suspect.Telemetry.NO_DATA);
            assertThat(s.reasons()).anyMatch(r -> r.contains("Короткая чистая история"));
        });
    }

    private static LogSeries shortBaseline(String host) {
        var stream = logSeries(host, List.of(new LogSeries.Line(START, FAILURE, null, null),
                new LogSeries.Line(START.plusSeconds(8), FAILURE, null, null)));
        return new LogSeries(stream.item(), stream.lines(),
                List.of(new TimeWindow(WINDOW.from(), START.minusSeconds(30))));
    }

    @Test
    void addressAliasesRemainAmbiguousEvenWithConfiguredEdge() {
        var other = new HostInfo("replica", "Replica", List.of(new Tag("service_alias", "db.internal")), List.of());
        var result = replay(List.of(DB, other, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 1), series("payments", FAILURE, 1));
        assertThat(result.calls()).allSatisfy(c -> assertThat(c.targets()).extracting(CallObservation.Target::host)
                .containsExactly("database", "replica"));
        assertThat(result.rank()).allMatch(s -> s.hypothesis().location() == Suspect.Location.INSUFFICIENT_DATA);
    }

    @Test
    void inboundResourceNameDoesNotImplicatePeerButAnOutboundServerResponseDoes() {
        for (var pair : List.of(List.of("gateway", "orders"), List.of("orders", "gateway"))) {
            String caller = pair.getFirst(), peer = pair.getLast();
            var hosts = List.of(new HostInfo(caller, caller, List.of(new Tag("depends_on", peer)), List.of()),
                    new HostInfo(peer, peer, List.of(), List.of()));
            var metric = new MetricSeries(new MonitoredItem(caller + "-latency", caller, "Latency", "request.time",
                    0, "ms", List.of()), sustainedChange(caller, "Latency", WINDOW, START, 10, 300).points());
            var inbound = replay(hosts, List.of(), series(caller, "ERROR GET /api/" + peer + "/42 status 500", 20));
            assertThat(inbound.calls()).isEmpty();
            assertThat(inbound.withTelemetry(List.of(metric), inbound.context.logs()).rank())
                    .noneMatch(s -> peer.equals(s.host()));
            var outbound = replay(hosts, List.of(), series(caller, "ERROR downstream " + peer + " responded 500", 20));
            assertThat(outbound.withTelemetry(List.of(metric), outbound.context.logs()).rank())
                    .anySatisfy(s -> {
                        assertThat(s.host()).isEqualTo(peer);
                        assertThat(s.reasons()).anyMatch(r -> r.contains("5xx") && r.contains(caller));
                    });
        }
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
        assertThat(result.rank()).noneMatch(s -> s.host().equals("database"));
    }

    @Test
    void localTimeoutAndClientErrorCannotImplicateDatabase() {
        var result = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", "ERROR timeout traceId=123", 1),
                series("payments", "ERROR downstream db.internal responded 400", 1));
        assertThat(result.calls()).singleElement().satisfies(c -> assertThat(c.kind()).isEqualTo(CallObservation.Kind.CLIENT_ERROR));
        assertThat(result.rank()).noneMatch(s -> s.host().equals("database"));
        var empty = replay(List.of(DB, ORDERS, PAYMENTS), List.of());
        assertThat(empty.calls()).isEmpty();
        assertThat(empty.rank()).singleElement().satisfies(s -> assertThat(s.score()).isEqualTo(0.1));
    }

    @Test
    void sharedTraceIdWithoutAddressOrSpanRelationshipDoesNotImplicateDatabase() {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", "{\"traceId\":\"shared\",\"spanId\":\"orders\",\"message\":\"timeout\"}", 1),
                series("payments", "{\"traceId\":\"shared\",\"spanId\":\"payments\",\"message\":\"timeout\"}", 1));
        assertThat(replay.calls()).isEmpty();
        assertThat(replay.context.graph().dependencies("orders")).containsExactly("database");
        assertThat(replay.rank()).noneMatch(s -> s.host().equals("database"));
        assertThat(replay.rank()).allMatch(s -> s.score() < 0.4);
    }

    @Test
    void failuresSeparatedInTimeDontCountAsOneOutage() {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(), series("orders", FAILURE, 1),
                logSeries("payments", List.of(new LogSeries.Line(START.minusSeconds(150), FAILURE, null, null))));
        assertThat(replay.calls()).hasSize(2);
        assertThat(replay.rank()).noneMatch(s -> s.host().equals("database"));
    }

    @Test
    void resultJsonCarriesReasonsObserversAndResolutionSources() throws Exception {
        var replay = replay(List.of(DB, ORDERS, PAYMENTS), List.of(),
                series("orders", FAILURE, 1), series("payments", FAILURE, 1));
        var result = new AnalysisResult(START, replay.context.scope(), replay.rank(), List.of(), List.of(),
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
        var parser = new GraphLogReader(new ObjectMapper());
        for (var stream : streams) {
            for (var line : stream.lines()) {
                parser.read(stream.item().host(), stream.item().itemId(), line.time(), line.text());
            }
        }
        var graph = new TagServiceGraphProvider().build(new Input(WINDOW.to(), catalog, edges, parser.spans, List.of()));
        var context = new IncidentContext(incident(5, "orders", "5xx", START), WINDOW, graph,
                hosts.stream().map(HostInfo::host).toList(), List.of(), List.of(streams));
        return new Replay(context, catalog);
    }

    private record Replay(IncidentContext context, Catalog catalog) {
        List<CallObservation> calls() {
            return DependencyEvidence.observe(context, catalog, new PatternLogEvidenceExtractor().extract(context));
        }

        Replay withTelemetry(List<MetricSeries> metrics, List<LogSeries> logs) {
            return new Replay(new IncidentContext(context.incident(), context.window(), context.graph(),
                    context.scope(), metrics, logs), catalog);
        }

        List<Suspect> rank() {
            var deviations = new RobustDeviationDetector().detect(context);
            var logs = new PatternLogEvidenceExtractor().extract(context);
            var direct = new GraphEvidenceRanker().rank(context, deviations, logs, calls());
            return DependencyEvidence.localize(context, deviations, logs, calls(), direct);
        }
    }
}
