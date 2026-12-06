package ru.itmo.advisor.analysis.graph;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.host;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.graph.IncidentImpact.AffectedService;
import ru.itmo.advisor.analysis.graph.IncidentImpact.ProblemRef;
import ru.itmo.advisor.analysis.graph.IncidentImpact.Status;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Suspect;

class IncidentImpactTest {
    private static final HostRef DATABASE = new HostRef("database", "База данных");
    private static final Problem ROOT_PROBLEM = new Problem(1, "database slow", 3, List.of(DATABASE), List.of(), START, null);
    private static final Suspect SOURCE = suspect(Suspect.Location.SERVICE);

    @Test
    void followsCallersOnceAndGroupsIncidentProblemsByTechnicalHostName() {
        var graph = new TagServiceGraphProvider().build(List.of(
                host("gateway", "orders"), host("orders", "payments", "database"), host("payments", "database"),
                host("frontend", "gateway"), host("database", "orders", "storage"), host("storage"),
                host("search", "storage"))).snapshot();
        var coincidence = new GraphSnapshot.Finding("search", "database", GraphSnapshot.Source.METRIC_COINCIDENCE,
                START, GraphSnapshot.Confidence.LOW, GraphSnapshot.Reason.COINCIDENCE, "одновременные отклонения");
        var partial = new GraphSnapshot(START, START, GraphSnapshot.Availability.PARTIAL, graph.edges(),
                List.of(coincidence), List.of());
        var orders = new HostRef("orders", "Заказы");
        var shared = new Problem(2, "5xx", 3, List.of(orders, new HostRef("gateway", "Шлюз"), orders),
                List.of(), START, START.plusSeconds(10));
        var latency = new Problem(3, "latency", 2, List.of(orders), List.of(), START.plusSeconds(5), null);
        var unrelated = new Problem(4, "queue full", 3, List.of(new HostRef("search", "Поиск")), List.of(), START, null);

        var incident = analyzed(partial, List.of(SOURCE), List.of(ROOT_PROBLEM, latency, unrelated, shared));
        var impact = IncidentImpact.assess(incident);

        assertThat(impact.status()).isEqualTo(Status.PARTIAL);
        assertThat(impact.source()).isEqualTo("database");
        var failure = new ProblemRef(2, "5xx");
        assertThat(impact.services()).containsExactly(
                new AffectedService("orders", 1, List.of(failure, new ProblemRef(3, "latency"))),
                new AffectedService("payments", 1, List.of()),
                new AffectedService("gateway", 2, List.of(failure)),
                new AffectedService("frontend", 3, List.of()));
    }

    @Test
    void distinguishesNoDependentsFromMissingMapOrUnlocalizedSource() {
        var graph = new TagServiceGraphProvider().build(List.of(host("database", "storage"), host("storage"))).snapshot();
        var problems = List.of(ROOT_PROBLEM);
        var leaf = analyzed(graph, List.of(SOURCE), problems);
        assertThat(IncidentImpact.assess(leaf)).isEqualTo(new IncidentImpact(Status.AVAILABLE, "database", List.of()));
        assertThat(IncidentImpact.assess(leaf.revised()).status()).isEqualTo(Status.STALE_ANALYSIS);
        assertThat(IncidentImpact.assess(Incident.open(UUID.randomUUID(), ROOT_PROBLEM))).isNull();

        var noEdges = new TagServiceGraphProvider().build(List.of(host("database"))).snapshot();
        assertThat(IncidentImpact.assess(analyzed(noEdges, List.of(SOURCE), problems)).status()).isEqualTo(Status.NO_GRAPH);
        assertThat(IncidentImpact.assess(analyzed(null, List.of(SOURCE), problems)).status()).isEqualTo(Status.NO_GRAPH);
        var unlocalized = List.of(List.<Suspect>of(), List.of(suspect(Suspect.Location.PATH)),
                List.of(suspect(Suspect.Location.INSUFFICIENT_DATA)), List.of(new Suspect("database", 0.1, START, List.of())));
        for (var suspects : unlocalized) {
            assertThat(IncidentImpact.assess(analyzed(graph, suspects, problems)))
                    .isEqualTo(new IncidentImpact(Status.NO_SERVICE_SOURCE, null, List.of()));
        }
    }

    private static Suspect suspect(Suspect.Location location) {
        return new Suspect("database", 0.8, START, List.of(),
                new Suspect.Hypothesis(location, location == Suspect.Location.PATH ? "storage" : "database",
                        Suspect.Telemetry.OBSERVED, List.of()));
    }

    private static Incident analyzed(GraphSnapshot graph, List<Suspect> suspects, List<Problem> problems) {
        var analysis = new AnalysisResult(START, List.of("database"), suspects, List.of(), List.of(), null, START, graph);
        return new Incident(UUID.randomUUID(), 1, ROOT_PROBLEM.triggerName(), 3, List.of(DATABASE), List.of(), START, null,
                IncidentStatus.OPEN, AnalysisStatus.DONE, analysis, null, problems);
    }
}
