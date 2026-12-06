package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;

class EpisodeAttributionTest {
    private final InMemoryIncidentRepository incidents = new InMemoryIncidentRepository();

    @Test
    void excludesOnlyClaimedMetricAndPatternWhileUnaffectedBaselinesRemainUsable() {
        var old = episode(401, "cache", START.minusSeconds(690), START.minusSeconds(620),
                new Tag("metric", "cpu"), new Tag("error_pattern", "Timeout <N>"));
        var current = episode(402, "cache", START, null, new Tag("metric", "disk"));
        var sample = START.minusSeconds(650);
        var point = new MetricSeries.Point(sample, 10);
        var cpu = new MetricSeries(item("cache", "cpu"), List.of(point));
        var disk = new MetricSeries(item("cache", "disk"), List.of(point));
        var healthy = new MetricSeries(item("healthy", "cpu"), List.of(point));
        var contested = new LogSeries.Line(sample, "ERROR Timeout 125", null, null);
        var unrelated = new LogSeries.Line(sample, "WARN Bad certificate", null, null);
        var logs = new LogSeries(item("cache", "app.log"), List.of(contested, unrelated));
        var window = new TimeWindow(START.minusSeconds(900), START.plusSeconds(60));
        var raw = new IncidentContext(current, window, ServiceGraph.empty(), List.of("cache", "healthy"),
                List.of(cpu, disk, healthy), List.of(logs));
        var scoped = EpisodeAttribution.apply(raw, List.of(old), incidents, Duration.ofMinutes(1), 2, new RobustDeviationDetector());

        assertThat(scoped.metrics().getFirst().points()).isEmpty();
        assertThat(scoped.metrics()).contains(disk, healthy);
        assertThat(scoped.logs().getFirst().lines()).containsExactly(unrelated);
        assertThat(scoped.episode().contextOnly()).anyMatch(s -> "Timeout <N>".equals(s.pattern()) && s.observations() == 1);
        assertThat(scoped.episode().previous()).isEmpty();
    }

    @Test
    void healthyMeasurementsAndInfoOnASharedNeighbourSurviveDuringThePreviousOutage() {
        var old = episode(410, "db", START.minusSeconds(240), START.minusSeconds(120));
        var current = episode(411, "orders", START, null);
        var window = new TimeWindow(START.minusSeconds(900), START.plusSeconds(60));
        var normal = IncidentFixtures.metricSeries("orders", "rps", window, Duration.ofSeconds(10), t -> 10);
        var burst = IncidentFixtures.metricSeries("orders", "latency", window, Duration.ofSeconds(10),
                t -> !t.isBefore(START.minusSeconds(230)) && t.isBefore(START.minusSeconds(120)) ? 90 : 10);
        var rps = new MetricSeries(item("orders", "rps"), normal.points());
        var latency = new MetricSeries(item("orders", "latency"), burst.points());
        var info = new LogSeries.Line(START.minusSeconds(200), "INFO Health check", null, null);
        var error = new LogSeries.Line(info.time(), "ERROR database timeout", null, null);
        var logs = new LogSeries(item("orders", "app.log"), List.of(info, error));
        var raw = new IncidentContext(current, window, new ServiceGraph(Map.of("orders", Set.of("db"))),
                List.of("orders", "db"), List.of(rps, latency), List.of(logs));
        var scoped = EpisodeAttribution.apply(raw, List.of(old), incidents, Duration.ofMinutes(1), 2, new RobustDeviationDetector());
        assertThat(scoped.metrics()).contains(rps);
        assertThat(scoped.metrics().getLast().points()).noneMatch(p -> p.value() == 90);
        assertThat(scoped.logs().getFirst().lines()).containsExactly(info);
    }

    @Test
    void adjacentHourlyTrendAndAnUnrelatedSeriesAreAvailableAfterEarlierOutage() {
        var current = episode(501, "db", START, null, new Tag("metric", "disk"));
        episode(500, "db", START.minusSeconds(4200), START.minusSeconds(3600), new Tag("metric", "cpu"));
        var affected = new MetricSeries.HourlyTrend(START.minusSeconds(7200), 60, 10, 11, 12);
        var earlier = new MetricSeries.HourlyTrend(START.minusSeconds(10800), 60, 10, 11, 12);
        var cpu = new MetricSeries(item("db", "cpu"), List.of(), List.of(earlier, affected));
        var disk = new MetricSeries(item("db", "disk"), List.of(), List.of(earlier, affected));
        var window = new TimeWindow(START.minusSeconds(900), START.plusSeconds(60));
        var raw = new IncidentContext(current, window, ServiceGraph.empty(), List.of("db"), List.of(cpu, disk), List.of());
        var scoped = EpisodeAttribution.apply(raw, List.of(), incidents, Duration.ofMinutes(1), 2, new RobustDeviationDetector());
        assertThat(scoped.metrics().getFirst().trends()).containsExactly(earlier);
        assertThat(scoped.metrics().getLast()).isEqualTo(disk);
    }

    @Test
    void previousOutageInShortReferenceUsesOlderCleanRawHistoryOnlyForTheAffectedItem() {
        var old = episode(610, "db", START.minusSeconds(600), START.minusSeconds(300), new Tag("metric", "cpu"));
        var current = episode(611, "db", START, null, new Tag("metric", "cpu"));
        var window = new TimeWindow(START.minusSeconds(900), START.plusSeconds(120));
        var early = IncidentFixtures.metricSeries("db", "cpu", MetricSeries.referenceBefore(START),
                Duration.ofSeconds(30), t -> 10);
        var local = IncidentFixtures.metricSeries("db", "cpu", window, Duration.ofSeconds(10),
                t -> t.isBefore(START.minusSeconds(300)) || !t.isBefore(START.minusSeconds(60)) ? 90 : 10);
        var cpu = new MetricSeries(item("db", "cpu"), local.points(), List.of(), early.points(), List.of(), false);
        var disk = new MetricSeries(item("db", "disk"), local.points());
        var input = new IncidentContext(current, window, ServiceGraph.empty(), List.of("db"), List.of(cpu, disk), List.of());
        var detector = new RobustDeviationDetector();
        var scoped = EpisodeAttribution.apply(input, List.of(old), incidents, Duration.ofMinutes(1), 2, detector);
        assertThat(scoped.metrics()).contains(disk);
        assertThat(scoped.episode().contextOnly()).anyMatch(s -> s.incidentId().equals(old.id())
                && s.itemId().equals(cpu.item().itemId()) && s.observations() == 60);
        var evaluated = detector.assess(scoped);
        assertThat(evaluated.deviations()).filteredOn(d -> d.itemId().equals(cpu.item().itemId()))
                .singleElement().satisfies(d -> {
                    assertThat(d.expected()).isEqualTo(10);
                    assertThat(d.startedAt()).isEqualTo(START.minusSeconds(60));
                });
    }

    private Incident episode(long id, String host, Instant from, Instant to, Tag... tags) {
        return incidents.createIfAbsent(Incident.open(UUID.randomUUID(),
                new Problem(id, "trigger " + id, 3, List.of(new HostRef(host, host)), List.of(tags), from, to))).orElseThrow();
    }

    private static MonitoredItem item(String host, String key) {
        return new MonitoredItem(host + "-" + key, host, key, key, key.endsWith(".log") ? 2 : 0, "", List.of());
    }
}
