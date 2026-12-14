package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntToDoubleFunction;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;

class ResourceTransitionTest {
    private static final Instant START = Instant.parse("2026-01-03T00:00:00Z");
    private static final TimeWindow WINDOW = new TimeWindow(START.minusSeconds(90), START.plusSeconds(45));
    private final RobustDeviationDetector detector = new RobustDeviationDetector();

    @Test
    void cpuMustRiseBeyondTrafficAndCapacityNoise() {
        var cpu = metric("cpu", t -> t < 0 ? 0.1 : 0.35);
        var demand = metric("demand", t -> 10);
        var capped = metric("cpu_limit", t -> 1);
        assertThat(detector.detect(List.of(cpu, demand, capped), WINDOW, START)).filteredOn(d -> d.metric().equals("cpu"))
                .singleElement().satisfies(d -> {
                    assertThat(d.startedAt()).isEqualTo(START);
                    assertThat(d.actual()).isEqualTo(0.35);
                });
        assertThat(detector.detect(List.of(cpu, metric("demand", t -> t < 0 ? 10 : 40)), WINDOW, START))
                .noneMatch(d -> d.metric().equals("cpu"));
        assertThat(detector.detect(List.of(cpu, demand, metric("cpu_limit", t -> 8)), WINDOW, START))
                .noneMatch(d -> d.metric().equals("cpu"));
        assertThat(detector.detect(List.of(metric("cpu", t -> t < 0 ? 0.4 : 0.05)), WINDOW, START)).isEmpty();
    }

    @Test
    void confirmsOverElapsedTimeAtOneSecondCadence() {
        var points = new ArrayList<MetricSeries.Point>();
        for (int t = -90; t < 45; t++) points.add(new MetricSeries.Point(START.plusSeconds(t), t < 0 ? 10 : 30));
        for (String kind : List.of("cpu", "heap")) {
            var series = new MetricSeries(metric(kind, t -> 0).item(), points);
            assertThat(detector.detect(List.of(series), WINDOW, START)).singleElement().satisfies(d ->
                    assertThat(d.startedAt()).isEqualTo(START));
        }
    }

    @Test
    void heapMustRetainGrowthAcrossSeveralScrapes() {
        var ordinary = metric("heap", t -> 100 + Math.floorMod(t, 20));
        var spike = metric("heap", t -> t == 0 ? 400 : 100 + Math.floorMod(t, 20));
        var retained = metric("heap", t -> (t < 0 ? 100 : 180) + Math.floorMod(t, 20));
        assertThat(detector.detect(List.of(ordinary, spike), WINDOW, START)).isEmpty();
        assertThat(detector.detect(List.of(retained), WINDOW, START)).singleElement().satisfies(d ->
                assertThat(d.startedAt()).isEqualTo(START));
    }

    @Test
    void oneObservedRestartTransitionSufficesWhilePlateausAndMissingPredecessorsDoNot() {
        for (var m : List.of(metric("recent_start", t -> t == 5 ? 1 : 0),
                metric("uptime", t -> t < 5 ? 500 + t : t - 5),
                metric("restart_count", t -> t < 5 ? 7 : 8))) {
            assertThat(detector.detect(List.of(m), WINDOW, START)).singleElement().satisfies(d ->
                    assertThat(d.startedAt()).isEqualTo(START.plusSeconds(5)));
            var gap = new MetricSeries(m.item(), m.points(), List.of(), List.of(),
                    List.of(new TimeWindow(START.minusSeconds(1), START.plusSeconds(5))), false);
            assertThat(detector.detect(List.of(gap), WINDOW, START)).isEmpty();
        }
        assertThat(detector.detect(List.of(metric("recent_start", t -> 1)), WINDOW, START)).isEmpty();
    }

    private static MetricSeries metric(String kind, IntToDoubleFunction value) {
        var points = new ArrayList<MetricSeries.Point>();
        for (int t = -90; t < 45; t += 5) points.add(new MetricSeries.Point(START.plusSeconds(t), value.applyAsDouble(t)));
        var item = new MonitoredItem(kind, "worker-x", kind, "custom." + kind, 0, "",
                List.of(new Tag("advisor.metric", kind)));
        return new MetricSeries(item, points);
    }
}
