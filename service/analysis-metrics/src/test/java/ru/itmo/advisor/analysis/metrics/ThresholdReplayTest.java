package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;

class ThresholdReplayTest {
    private static final Instant START = Instant.parse("2026-10-25T10:00:00Z");

    private ThresholdReplay.Episode episode(String event, double... values) {
        var points = new ArrayList<Point>();
        for (int i = 0; i < values.length; i++) points.add(new Point(START.plusSeconds(60L * i), values[i]));
        return new ThresholdReplay.Episode(UUID.randomUUID(), event, new TimeWindow(START, START.plusSeconds(300)),
                START.plusSeconds(300), points.getLast().time(), points);
    }

    @Test
    void reportsIndividualLeadsAndCountsInstantJumpsWithoutGivingThemAnyGain() {
        var a = episode("10", 10, 10, 12, 10, 10, 30, 60, 110);
        var b = episode("20", 10, 10, 20, 10, 10, 40, 110);
        var instant = episode("30", 10, 10, 10, 10, 10, 110);
        var estimate = new ThresholdReplay(">", 100, 0).estimate(List.of(a, b, instant)).orElseThrow();
        assertThat(estimate.threshold()).isEqualTo("30");
        assertThat(estimate.normalMax()).isEqualTo(20);
        assertThat(estimate.normalSamples()).isEqualTo(15);
        assertThat(estimate.incidents()).extracting(ThresholdReplay.Evidence::gainSeconds).containsExactly(60L, 60L, 0L);
        assertThat(estimate.incidents().getFirst().incidentId()).isEqualTo(a.incidentId());
        assertThat(estimate.incidents().getFirst().valueAtAlarm()).isEqualTo(110);
    }

    @Test
    void replaysTimeAverageWithWarmupAndHandlesFallingValues() {
        var run = episode("15", 100, 100, 100, 100, 100, 100, 100, 50, 30, 0);
        // Two minute mean: 75, 40, 15. Raw 30 alone does not cross the old threshold.
        var e = new ThresholdReplay("<=", 25, 120).estimate(List.of(
                new ThresholdReplay.Episode(run.incidentId(), run.eventId(), new TimeWindow(START, START.plusSeconds(420)),
                        START.plusSeconds(420), run.firedAt(), run.history()))).orElseThrow();
        assertThat(e.threshold()).isEqualTo("70");
        assertThat(e.incidents().getFirst().gainSeconds()).isEqualTo(60);
        assertThat(e.incidents().getFirst().valueAtProposedAlarm()).isEqualTo(40);
    }

    @Test
    void inclusiveComparisonIgnoresFlatPrecursorsAndPreservesNarrowSeparationAtLargeValues() {
        var gradual = episode("10", 1000000, 1000000, 1000000, 1000000, 1000000, 1000001, 1000003);
        var instant = episode("20", 1000000, 1000000, 1000000, 1000000, 1000000, 1000000, 1000003);
        var estimate = new ThresholdReplay(">=", 1000002, 0).estimate(List.of(gradual, instant)).orElseThrow();
        assertThat(estimate.threshold()).isEqualTo("1000000.5");
        assertThat(estimate.incidents()).extracting(ThresholdReplay.Evidence::gainSeconds).containsExactly(60L, 0L);
    }

    @Test
    void isolatedSpikeBeforeTheActualAlarmDoesNotCountAsEarlyDetection() {
        var run = episode("15", 10, 10, 10, 10, 10, 70, 10, 110);
        assertThat(new ThresholdReplay(">", 100, 0).estimate(List.of(run))).isEmpty();
    }

    @Test
    void requiresAnObservedNormalRangeAnEarlierCrossingAndAReproducibleOriginalAlarm() {
        var replay = new ThresholdReplay(">", 100, 0);
        assertThat(replay.estimate(List.of())).isEmpty();
        assertThat(replay.estimate(List.of(episode("1", 0, 0, 0, 0, 0, 150)))).isEmpty();
        assertThat(replay.estimate(List.of(episode("2", 0, 0, 0, 0, 0, 110, 150)))).isEmpty();
        assertThat(replay.estimate(List.of(episode("3", 0, 0, 0, 0, 0, 25, 100.0000001)))).isEmpty();
        assertThat(replay.estimate(List.of(episode("4", 150, 0, 0, 0, 0, 55, 150)))).isEmpty();
        assertThat(replay.estimate(List.of(episode("5", 0, 0, 0, Double.NaN, 0, 55, 150)))).isEmpty();
    }
}
