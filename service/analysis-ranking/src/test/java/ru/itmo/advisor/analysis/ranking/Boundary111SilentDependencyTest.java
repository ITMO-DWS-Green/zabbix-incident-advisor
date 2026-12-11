package ru.itmo.advisor.analysis.ranking;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.CallObservation;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.TimeWindow;

/**
 * #111 — молчащая БД. Источник не отдаёт ни метрик, ни логов; его вина видна только косвенно,
 * через симптомы и логи зависимых сервисов.
 */
class Boundary111SilentDependencyTest {

    private static final Instant START = Instant.parse("2026-11-20T12:00:00Z");
    private static final ServiceGraph GRAPH = new ServiceGraph(Map.of("orders", Set.of("database")));
    private final GraphEvidenceRanker ranker = new GraphEvidenceRanker();

    /**
     * database молчит, orders ловит 5xx и прямо называет database в логе. Источник должен быть
     * локализован косвенно, а не приписан зависимому только потому, что он единственный, у кого
     * есть наблюдения.
     */
    @Test
    @Tag("mvp-target")
    void silentDependencyNamedInDependentLogIsLocalizedIndirectly() {
        var result = ranker.rank(context(GRAPH, List.of("orders", "database")),
                List.of(new MetricDeviation("orders", "orders-1", "Доля 5xx", "", 0.01, 0.6, START, 10)),
                List.of(new LogEvidence("orders", "orders-log", "downstream database responded 500",
                        "downstream database responded 500", 120, START, true)),
                List.of(new CallObservation("orders", "database", List.of(new CallObservation.Target("database",
                        List.of("Zabbix host"))), START, START, CallObservation.Kind.SERVER_ERROR,
                        CallObservation.Quality.CORROBORATING, "orders-log", GraphSnapshot.Source.HOST_TAG, true)));

        assertThat(result).isNotEmpty();
        assertThat(result.getFirst().host()).isEqualTo("database");
    }

    private static IncidentContext context(ServiceGraph graph, List<String> scope) {
        Incident incident = new Incident(UUID.randomUUID(), 1, "orders: доля 5xx", 3,
                List.of(new HostRef(scope.getFirst(), "test")),
                List.of(), START, null, IncidentStatus.OPEN, AnalysisStatus.PENDING, null, null);
        return new IncidentContext(incident, new TimeWindow(START.minusSeconds(900), START.plusSeconds(600)),
                graph, scope, List.of(new MetricSeries(new MonitoredItem("orders-1", "orders",
                        "Доля 5xx", "testserver.error_rate", 0, "", List.of()), List.of())), List.of());
    }
}
