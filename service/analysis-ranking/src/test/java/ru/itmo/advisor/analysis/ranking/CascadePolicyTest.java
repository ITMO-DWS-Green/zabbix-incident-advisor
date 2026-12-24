package ru.itmo.advisor.analysis.ranking;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.*;
import ru.itmo.advisor.domain.port.CauseSymptomPolicy.Recommendation;

class CascadePolicyTest {
    private final Instant now = Instant.parse("2026-12-01T00:00:00Z");
    private final Problem db = problem(30, "database");
    private final Problem orders = problem(20, "orders");
    private final Problem gateway = problem(10, "gateway");
    private final List<Suspect> single = List.of(new Suspect("database", 0.9, now, List.of()));
    private final List<CallObservation> calls = List.of(call("gateway", "orders"), call("orders", "database"));

    private Problem problem(long id, String host) {
        return new Problem(id, host + ": доля 5xx выше нормы", 4, List.of(new HostRef(host, host)),
                List.of(), now, null);
    }

    private CallObservation call(String from, String to) {
        return new CallObservation(from, to, List.of(new CallObservation.Target(to, List.of())), now, now,
                CallObservation.Kind.SERVER_ERROR, CallObservation.Quality.CORROBORATING, "1",
                GraphSnapshot.Source.HOST_TAG, true);
    }

    private List<Recommendation> recommend(List<Suspect> suspects, List<CallObservation> evidence, Problem... events) {
        var incident = Incident.open(UUID.randomUUID(), events[0]).withProblems(List.of(events));
        var window = new TimeWindow(now, now.plusSeconds(60));
        var episode = new EpisodeAnalysis(incident.revision(), incident.problemEventIds(), window, window, window,
                List.of(), List.of());
        var result = new AnalysisResult(now, List.of(), suspects, List.of(), List.of(), null, now, null,
                episode, evidence, Diagnosis.from(suspects));
        return new CascadePolicy().recommend(new Incident(incident.id(), incident.problemEventId(), "", 4,
                incident.hosts(), List.of(), now, null, IncidentStatus.OPEN, AnalysisStatus.DONE, result, null,
                incident.problems(), incident.revision()));
    }

    @Test
    void followsFailuresToExactRootEvenWhenGatewayTriggeredFirst() {
        assertThat(recommend(single, calls, gateway, orders, db, problem(40, "independent")))
                .containsExactlyInAnyOrder(new Recommendation(30, 10, "gateway → orders → database"),
                        new Recommendation(30, 20, "orders → database"));
    }

    @Test
    void distinguishesTimeoutFromServerErrorsButDoesNotGuessBetweenDuplicateTriggers() {
        var latency = new Problem(21, "orders: задержка выше 1 с", 4, orders.hosts(), List.of(), now, null);
        var timeout = new CallObservation("orders", "database", calls.getLast().targets(), now, now,
                CallObservation.Kind.TIMEOUT, CallObservation.Quality.CORROBORATING, "2",
                GraphSnapshot.Source.HOST_TAG, true);
        assertThat(recommend(single, List.of(timeout), orders, latency, db))
                .extracting(Recommendation::symptomEventId).containsExactlyInAnyOrder(20L, 21L);
        assertThat(recommend(single, calls, latency, db)).isEmpty();
        assertThat(recommend(single, calls, orders, problem(22, "orders"), db)).isEmpty();
    }

    @Test
    void refusesIndependentFailuresAmbiguityAndRecovery() {
        assertThat(recommend(single, List.of(), orders, db)).isEmpty();
        assertThat(recommend(single, calls, orders, gateway)).isEmpty();
        assertThat(recommend(single, calls, orders, db, problem(31, "database"))).isEmpty();
        assertThat(recommend(single, calls, orders, db.recoveredAt(now))).isEmpty();
        assertThat(recommend(single, calls, orders.recoveredAt(now), db)).isEmpty();
        assertThat(recommend(List.of(), calls, orders, db)).isEmpty();
        assertThat(recommend(List.of(single.getFirst(), new Suspect("orders", 0.88, now, List.of())),
                calls, orders, db)).isEmpty();
    }
}
