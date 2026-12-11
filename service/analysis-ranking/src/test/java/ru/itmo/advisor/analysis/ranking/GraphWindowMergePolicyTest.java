package ru.itmo.advisor.analysis.ranking;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Tag;

/** Объединение проблем в инцидент на карте стенда: gateway → orders → payments → database, orders → database. */
class GraphWindowMergePolicyTest {

    private static final Instant T0 = Instant.parse("2026-10-29T12:00:00Z");
    private static final ServiceGraph STAND = new ServiceGraph(Map.of(
            "gateway", Set.of("orders"),
            "orders", Set.of("payments", "database"),
            "payments", Set.of("database")));

    private final GraphWindowMergePolicy policy = new GraphWindowMergePolicy(Duration.ofSeconds(60));
    private long nextEventId = 1;

    @Test
    void cascadeFromDatabaseIsOneIncident() {
        // cascade-database: задержка на database, следом таймауты у всех, кто от неё зависит
        List<Incident> incidents = group(policy, STAND,
                problem("database", 0), problem("orders", 10), problem("payments", 12), problem("gateway", 20),
                problem("orders", 25));

        assertThat(incidents).singleElement()
                .satisfies(i -> assertThat(i.problems()).hasSize(5))
                .satisfies(i -> assertThat(i.hostNames()).containsExactlyInAnyOrder(
                        "database", "orders", "payments", "gateway"));
    }

    @Test
    void cascadeArrivingOutOfOrderIsStillOneIncident() {
        List<Incident> incidents = group(policy, STAND,
                problem("gateway", 15), problem("database", 0), problem("orders", 8));

        assertThat(incidents).singleElement()
                .satisfies(i -> assertThat(i.problemEventId()).isEqualTo(2))
                .satisfies(i -> assertThat(i.startedAt()).isEqualTo(T0));
    }

    @Test
    void independentFaultLaterOnRelatedServiceIsSecondIncident() {
        // two-incidents: 5xx на database, через минуту — утечка памяти на gateway
        List<Incident> incidents = group(policy, STAND,
                problem("database", 0), problem("orders", 10), problem("gateway", 15),
                problem("gateway", "memory", 75));

        assertThat(incidents).hasSize(2);
        assertThat(incidents.get(0).problems()).hasSize(3);
        assertThat(incidents.get(1).hostNames()).containsExactly("gateway");
    }

    @Test
    void crashedSourceWithLateNodataJoinsItsCascade() {
        // database упала: у зависимых сразу 5xx, у неё самой — только «нет ответа больше минуты» через 64 с
        List<Incident> incidents = group(policy, STAND,
                problem("orders", 0), problem("payments", 1), problem("gateway", 4), problem("database", 64));

        assertThat(incidents).singleElement()
                .satisfies(i -> assertThat(i.hostNames()).contains("database"));
    }

    @Test
    void lateCauseNeedsOpenSymptomsAndHasALimit() {
        Problem orders = problem("orders", 0);
        Incident over = Incident.open(UUID.randomUUID(), orders).withProblems(List.of(
                new Problem(orders.eventId(), orders.triggerName(), 3, orders.hosts(), List.of(), orders.startedAt(),
                        T0.plusSeconds(50))));

        assertThat(policy.mergeInto(problem("database", 64), List.of(over), STAND)).isEmpty();

        Incident ongoing = Incident.open(UUID.randomUUID(), problem("orders", 0));
        assertThat(policy.mergeInto(problem("database", 64), List.of(ongoing), STAND)).contains(ongoing);
        assertThat(policy.mergeInto(problem("database", 121), List.of(ongoing), STAND)).isEmpty();
        // поздний сбой на зависимом сервисе или там, где уже есть симптом, — не причина, а отдельный сбой
        assertThat(policy.mergeInto(problem("gateway", 64), List.of(ongoing), STAND)).isEmpty();
        assertThat(policy.mergeInto(problem("orders", "memory", 64), List.of(ongoing), STAND)).isEmpty();
        assertThat(policy.mergeInto(problem("orders", 640), List.of(ongoing), STAND)).contains(ongoing);
    }

    @Test
    void unrelatedServicesAreSeparateEvenAtTheSameTime() {
        ServiceGraph graph = new ServiceGraph(Map.of("shop", Set.of("db"), "billing", Set.of("ledger")));

        assertThat(group(policy, graph, problem("db", 0), problem("ledger", 5))).hasSize(2);
    }

    @Test
    void sharedDependencyAndDifferentSignalsOnOneHostAreInsufficientForMerging() {
        var shared = new ServiceGraph(Map.of("a", Set.of("db"), "b", Set.of("db")));
        assertThat(group(policy, shared, problem("a", 0), problem("b", 1))).hasSize(2);
        assertThat(group(policy, shared, problem("a", "disk full", 0), problem("a", "bad certificate", 1))).hasSize(2);
        var a = Incident.open(UUID.randomUUID(), problem("a", 0));
        var b = Incident.open(UUID.randomUUID(), problem("b", 1));
        assertThat(policy.mergeInto(problem("db", 2), List.of(a, b), shared)).isEmpty();
    }

    @Test
    void sameHostMergesWithoutGraph() {
        assertThat(group(policy, ServiceGraph.empty(), problem("database", 0), problem("database", 30)))
                .singleElement().satisfies(i -> assertThat(i.problems()).hasSize(2));
    }

    @Test
    void overlappingAvailabilityAndLatencySignalsOnOneHostAreGroupedWithoutTags() {
        var latency = problem("ledger", "ledger: средняя задержка выше 800 мс", 0);
        var down = problem("ledger", "ledger: сервис недоступен", 20);
        assertThat(group(policy, ServiceGraph.empty(), latency, down)).singleElement()
                .satisfies(i -> assertThat(i.problems()).containsExactly(latency, down));

        var recovered = new Problem(latency.eventId(), latency.triggerName(), latency.severity(), latency.hosts(),
                latency.tags(), latency.startedAt(), T0.plusSeconds(10));
        assertThat(group(policy, ServiceGraph.empty(), recovered, down)).hasSize(2);
    }

    @Test
    void derivedIndicatorsJoinLocalHttpFailuresButDoNotConnectTwoPossibleCauses() {
        var client = problem("a", "rate", 0, new Tag("advisor.signal", "client_errors"));
        var server = problem("b", "failures", 1, new Tag("advisor.signal", "server_errors"));
        var anomaly = problem("b", "composite", 5, new Tag("advisor.signal", "anomaly"));
        var novelty = problem("b", "patterns", 8, new Tag("metric", "advisor.log.new_signatures_5m"));
        var graph = new ServiceGraph(Map.of("a", Set.of("b")));
        assertThat(group(policy, graph, client, server, novelty, anomaly)).extracting(Incident::problems)
                .containsExactly(List.of(client), List.of(server, anomaly, novelty));
        assertThat(group(policy, graph, novelty, anomaly, server, client)).extracting(Incident::problems)
                .containsExactly(List.of(server, anomaly, novelty), List.of(client));
        // A caller can return a gateway error when its dependency rejects the request.
        assertThat(group(policy, new ServiceGraph(Map.of("b", Set.of("a"))), server, client)).hasSize(1);
        var heap = problem("b", "retained heap", 3, new Tag("advisor.signal", "heap_growth"));
        assertThat(group(policy, graph, client, heap)).hasSize(2);
    }

    @Test
    void activeAndRecoveredInstancesOfTheSameIndicatorRemainSeparate() {
        var anomaly = problem("a", "composite", 0, new Tag("advisor.signal", "anomaly"));
        var errors = problem("a", "failures", 2, new Tag("advisor.signal", "server_errors"));
        var repeat = problem("a", "composite", 11, new Tag("advisor.signal", "anomaly"));
        assertThat(group(policy, ServiceGraph.empty(), anomaly.recoveredAt(T0.plusSeconds(10)), errors, repeat))
                .extracting(Incident::problems)
                .containsExactly(List.of(anomaly.recoveredAt(T0.plusSeconds(10)), errors), List.of(repeat));
    }

    @Test
    void paraphrasesOnOneHostMergeInEventTimeWithoutAGraph() {
        var noReply = problem("orders", "orders: НЕТ ОТВЕТА больше минуты", 50);
        var unavailable = problem("orders", "orders: сервис недоступен", 0);
        var timeout = problem("orders", "Connection timed out", 60);
        assertThat(group(policy, ServiceGraph.empty(), noReply, unavailable, timeout))
                .singleElement().satisfies(i -> assertThat(i.problems()).containsExactly(unavailable, noReply, timeout));
    }

    @Test
    void descriptiveTagsCanSupplyTheSymptomButSharedMetadataCannot() {
        var a = problem("api", "Проверка 001", 0, new Tag("symptom", "диск заполнен"));
        var b = problem("api", "Warning 42", 1, new Tag("error_pattern", "low_disk_space"));
        var c = problem("api", "Время ответа выше нормы", 2);
        var d = problem("api", "Нет ответа", 3);
        assertThat(group(policy, ServiceGraph.empty(), a, b, c, d))
                .extracting(Incident::problems).containsExactly(List.of(a, b), List.of(c), List.of(d));

        Tag team = new Tag("team", "timeout");
        assertThat(group(policy, ServiceGraph.empty(), problem("timeout", "timeout: probe A", 0, team),
                problem("timeout", "timeout: probe B", 1, team))).hasSize(2);
    }

    @Test
    void aSharedTemplateWithDifferentResourcesIsInsufficient() {
        assertThat(group(policy, ServiceGraph.empty(),
                problem("db", "Высокая загрузка процессора", 0), problem("db", "Высокая загрузка диска", 1),
                problem("db", "Не хватает памяти", 2), problem("db", "Не хватает мощности", 3))).hasSize(4);
    }

    @Test
    void semanticMatchRequiresOverlappingProblemsOnSameHostInsideTheOriginalWindow() {
        var a = problem("orders", "Не отвечает", 0);
        var b = problem("orders", "Таймаут", 60);
        var c = problem("orders", "Недоступен", 61);
        var otherHost = problem("payments", "Unavailable", 10);
        assertThat(group(policy, ServiceGraph.empty(), a, b, c, otherHost))
                .extracting(Incident::problems).containsExactly(List.of(a, b), List.of(c), List.of(otherHost));
        assertThat(group(policy, ServiceGraph.empty(), a.recoveredAt(T0.plusSeconds(60)), b)).hasSize(2);
        assertThat(group(new GraphWindowMergePolicy(Duration.ZERO), STAND, a, b)).hasSize(2);
    }

    @Test
    void ambiguousParaphraseStartsSeparatelyAndExactSignalWins() {
        Incident first = Incident.open(UUID.randomUUID(), problem("orders", "Таймаут", 0));
        Incident second = Incident.open(UUID.randomUUID(), problem("orders", "Недоступен", 80));
        var candidates = List.of(first, second);
        assertThat(policy.mergeInto(problem("orders", "Нет ответа", 40), candidates, STAND)).isEmpty();
        assertThat(policy.mergeInto(problem("orders", "Таймаут", 40), candidates, STAND)).contains(first);

        Incident database = Incident.open(UUID.randomUUID(), problem("database", "Диск заполнен", 5));
        assertThat(policy.mergeInto(problem("orders", "Нет ответа", 10), List.of(database, first), STAND))
                .contains(first);
    }

    @Test
    void windowIsConfigurable() {
        Problem[] twoFaults = {problem("database", 0), problem("gateway", 75)};

        assertThat(group(policy, STAND, twoFaults)).hasSize(2);
        assertThat(group(new GraphWindowMergePolicy(Duration.ofMinutes(2)), STAND, twoFaults)).hasSize(1);
        assertThat(group(new GraphWindowMergePolicy(Duration.ZERO), STAND,
                problem("database", 0), problem("database", 1))).hasSize(2);
    }

    /** Как IncidentService: каждая проблема — в найденный открытый инцидент или в новый. */
    private static List<Incident> group(GraphWindowMergePolicy policy, ServiceGraph graph, Problem... problems) {
        List<Incident> incidents = new ArrayList<>();
        for (Problem p : problems) {
            Optional<Incident> target = policy.mergeInto(p, List.copyOf(incidents), graph);
            if (target.isPresent()) {
                incidents.set(incidents.indexOf(target.get()), target.get().withProblem(p));
            } else {
                incidents.add(Incident.open(UUID.randomUUID(), p));
            }
        }
        return incidents;
    }

    private Problem problem(String host, int atSeconds) {
        return problem(host, host + ": проблема", atSeconds);
    }

    private Problem problem(String host, String name, int atSeconds, Tag... tags) {
        return new Problem(nextEventId++, name, 3, List.of(new HostRef(host, host)), List.of(tags),
                T0.plusSeconds(atSeconds), null);
    }
}
