package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricAssessment.Phase;
import ru.itmo.advisor.domain.model.MetricAssessment.Status;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.MetricDeviationDetector.Result;

class MetricReliabilityTest {
    private static final Instant END = START.plus(Duration.ofHours(48));
    private static final Instant LOOKBACK = START.minusSeconds(900);
    private static final Instant ARCHIVE = MetricSeries.referenceBefore(START).from();
    private static final MonitoredItem ITEM = new MonitoredItem("17", "db", "latency", "latency", 0, "ms", List.of());
    private final RobustDeviationDetector detector = new RobustDeviationDetector();

    @Test
    void open48HoursPreservesReferenceAndOnsetWhileCurrentPhaseCanRecover() {
        Instant onset = START.minusSeconds(120);
        var prior = points(ARCHIVE, LOOKBACK, t -> 100);
        var stream = points(LOOKBACK, END, t -> t.isBefore(onset) || !t.isBefore(END.minusSeconds(300)) ? 100 : 400);
        var initial = evaluate(START.plusSeconds(180), "latency high", prior, stream, List.of());
        var replay = evaluate(END, "latency high", prior, stream, List.of());
        assertThat(replay.deviations()).isEqualTo(initial.deviations()).singleElement().satisfies(d -> {
            assertThat(d.startedAt()).isEqualTo(onset);
            assertThat(d.expected()).isEqualTo(100);
        });
        var a = initial.assessments().getFirst();
        var b = replay.assessments().getFirst();
        assertThat(a.currentState()).isEqualTo(Phase.DEVIATING);
        assertThat(b.currentState()).isEqualTo(Phase.WITHIN_BASELINE);
        assertThat(b.reference()).isEqualTo(a.reference());
        assertThat(b.expectedAtTrigger()).isEqualTo(a.expectedAtTrigger());
        assertThat(b.version()).isEqualTo(a.version());
    }

    @Test
    void earlierCleanRawIntervalDatesLateTriggerAndUnrelatedModeChangeAbstains() {
        Instant onset = START.minus(Duration.ofHours(6));
        var prior = points(ARCHIVE, LOOKBACK, t -> t.isBefore(onset) ? 100 : 400);
        var recent = points(LOOKBACK, END, t -> 400);
        var late = evaluate(END, "latency high", prior, recent, List.of());
        assertThat(late.deviations()).singleElement().satisfies(d -> {
            assertThat(d.expected()).isEqualTo(100);
            assertThat(d.startedAt()).isEqualTo(onset);
        });
        assertThat(late.assessments().getFirst().reference().window()).isEqualTo(MetricSeries.referenceBefore(START));
        assertThat(late.assessments().getFirst().currentState()).isEqualTo(Phase.DEVIATING);

        var mode = evaluate(END, "disk full", prior, recent, List.of());
        assertThat(mode.deviations()).isEmpty();
        assertThat(mode.assessments()).singleElement().satisfies(a -> {
            assertThat(a.status()).isEqualTo(Status.BASELINE_CONFLICT);
            assertThat(a.currentState()).isEqualTo(Phase.UNKNOWN);
            assertThat(a.reason()).contains("режима");
        });
    }

    @Test
    void preexistingShiftThatRecoveredBeforeFirstTriggerDoesNotBelongToEpisode() {
        var onset = START.minus(Duration.ofHours(6));
        var earlier = points(ARCHIVE, LOOKBACK, t -> t.isBefore(onset) ? 100 : 400);
        var recent = points(LOOKBACK, START.plusSeconds(180), t -> t.isBefore(START.minusSeconds(120)) ? 400 : 100);
        var result = evaluate(START.plusSeconds(180), "latency high", earlier, recent, List.of());
        assertThat(result.deviations()).isEmpty();
        assertThat(result.assessments().getFirst().status()).isEqualTo(Status.BASELINE_CONFLICT);
    }

    @Test
    void shortContaminationAtTheEndOfLocalHistoryDoesNotClipOnsetToTheSearchBoundary() {
        var onset = START.minusSeconds(360);
        var earlier = points(ARCHIVE, LOOKBACK, t -> 100);
        var recent = points(LOOKBACK, START.plusSeconds(180), t -> t.isBefore(onset) ? 100 : 400);
        var linked = evaluate(START.plusSeconds(180), "latency high", earlier, recent, List.of());
        assertThat(linked.deviations()).singleElement().satisfies(d -> assertThat(d.startedAt()).isEqualTo(onset));
        var mode = evaluate(START.plusSeconds(180), "disk full", earlier, recent, List.of());
        assertThat(mode.deviations()).isEmpty();
        assertThat(mode.assessments().getFirst().status()).isEqualTo(Status.BASELINE_CONFLICT);
    }

    @Test
    void missingHealthyHistoryIsExplicitEvenWith48HoursOfOnlyBadValues() {
        var faulty = points(START.minus(Duration.ofHours(48)), LOOKBACK, t -> 400);
        var recent = points(LOOKBACK, END, t -> 400);
        var result = evaluate(END, "latency high", faulty, recent, List.of());
        assertThat(result.deviations()).isEmpty();
        assertThat(result.assessments()).singleElement().satisfies(a -> {
            assertThat(a.status()).isEqualTo(Status.INSUFFICIENT_DATA);
            assertThat(a.reason()).contains("здоровой");
            assertThat(a.expectedAtTrigger()).isNull();
            assertThat(a.trendHours()).isZero();
            assertThat(a.currentState()).isEqualTo(Phase.UNKNOWN);
        });
    }

    @Test
    void clusteredColdStartAndUnstableSpreadCannotSupplyEvidence() {
        var cluster = new ArrayList<Point>();
        for (int i = 0; i < 80; i++) cluster.add(new Point(START.minusSeconds(400).plusNanos(i), 100));
        cluster.addAll(points(START, START.plusSeconds(180), t -> 400));
        assertThat(evaluate(END, "latency high", List.of(), cluster, List.of()).assessments().getFirst().status())
                .isEqualTo(Status.INSUFFICIENT_DATA);

        var changed = new ArrayList<Point>();
        for (int i = 0; i < 20; i++) changed.add(new Point(LOOKBACK.plusSeconds(30L * i),
                i < 10 ? 100 : i % 2 == 0 ? 50 : 150));
        changed.addAll(points(START, START.plusSeconds(180), t -> 400));
        assertThat(evaluate(END, "latency high", List.of(), changed, List.of()).assessments().getFirst().status())
                .isEqualTo(Status.BASELINE_CONFLICT);
    }

    @Test
    void missingTransitionAndUnobservedTailStayUnknown() {
        var onset = START.minus(Duration.ofHours(6));
        var prior = points(ARCHIVE, LOOKBACK, t -> t.isBefore(onset) ? 100 : 400);
        var recent = points(LOOKBACK, START.plusSeconds(180), t -> 400);
        var gap = new TimeWindow(onset.minusSeconds(60), onset.plusSeconds(60));
        var result = evaluate(END, "latency high", prior, recent, List.of(gap));
        assertThat(result.deviations()).isEmpty();
        assertThat(result.assessments().getFirst().incompleteHistory()).containsExactly(gap);
        assertThat(result.assessments().getFirst().currentState()).isEqualTo(Phase.UNKNOWN);
        var known = evaluate(END, "latency high", prior, recent, List.of());
        assertThat(known.deviations()).hasSize(1);
        assertThat(known.assessments().getFirst().currentState()).isEqualTo(Phase.UNKNOWN);
    }

    @Test
    void distinctNanosecondsInOneBurstCannotConfirmPersistence() {
        var stream = new ArrayList<>(points(LOOKBACK, START.minusSeconds(300), t -> 100));
        for (int i = 0; i < 10; i++) stream.add(new Point(START.plusNanos(i), 400));
        assertThat(evaluate(END, "latency high", List.of(), stream, List.of()).deviations()).isEmpty();
    }

    private Result evaluate(Instant end, String trigger, List<Point> prior, List<Point> raw, List<TimeWindow> missing) {
        var series = new MetricSeries(ITEM, raw, List.of(), prior, missing, false);
        return detector.assess(new IncidentContext(incident(109, "db", trigger, START), new TimeWindow(LOOKBACK, end),
                ServiceGraph.empty(), List.of("db"), List.of(series), List.of()));
    }

    private static List<Point> points(Instant start, Instant end, ToDoubleFunction<Instant> value) {
        List<Point> points = new ArrayList<>();
        for (Instant at = start; at.isBefore(end); at = at.plusSeconds(30)) points.add(new Point(at, value.applyAsDouble(at)));
        return points;
    }
}
