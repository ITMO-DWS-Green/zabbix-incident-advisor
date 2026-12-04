package ru.itmo.advisor.analysis.logs;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.logSeries;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.*;

class LogGrowthReplayTest {
    private static final Instant SPLIT = START.minusSeconds(300);
    private static final int[] STABLE = {50, 50, 50, 50, 50, 50};
    private static final int[] DOUBLE = {100, 100, 100, 100, 100, 100};

    private IncidentContext replay(int[] before, int[] after, int trafficBefore, int trafficAfter) {
        var window = new TimeWindow(SPLIT.minusSeconds(60L * before.length), SPLIT.plusSeconds(60L * after.length));
        var lines = new ArrayList<LogSeries.Line>();
        var requests = new ArrayList<MetricSeries.Point>();
        var errors = new ArrayList<MetricSeries.Point>();
        for (int i = 0; i < before.length + after.length; i++) {
            boolean baseline = i < before.length;
            Instant minute = window.from().plusSeconds(60L * i);
            int count = baseline ? before[i] : after[i - before.length];
            for (int j = 0; j < count; j++) {
                var line = new LogSeries.Line(minute.plusMillis(60000L * j / count), "ERROR Timeout", null, null);
                lines.add(line);
                lines.add(line); // Same Zabbix record delivered twice.
            }
            int rate = baseline ? trafficBefore : trafficAfter;
            if (rate > 0) for (int s = 0; s < 60; s += 5) {
                requests.add(new MetricSeries.Point(minute.plusSeconds(s), rate));
                errors.add(new MetricSeries.Point(minute.plusSeconds(s), count / (60.0 * rate)));
            }
        }
        var metrics = List.of(metric("testserver.rps", requests), metric("testserver.error_rate", errors));
        return new IncidentContext(incident(1, "api", "timeout", START), window, ServiceGraph.empty(),
                List.of("api"), metrics, List.of(logSeries("api", lines)));
    }

    private static MetricSeries metric(String key, List<MetricSeries.Point> points) {
        return new MetricSeries(new MonitoredItem(key, "api", key, key, 0, "", List.of()), points);
    }

    private static List<LogEvidence> extract(IncidentContext c) {
        return new PatternLogEvidenceExtractor().extract(c);
    }

    @Test
    void doublesAtConstantTrafficEvenWithAnotherNewPattern() {
        var c = replay(STABLE, DOUBLE, 10, 10);
        var lines = new ArrayList<>(c.logs().getFirst().lines());
        lines.add(new LogSeries.Line(START, "WARN Other", null, null));
        var mixed = new IncidentContext(c.incident(), c.window(), c.graph(), c.scope(), c.metrics(), List.of(logSeries("api", lines)));
        assertThat(extract(mixed)).extracting(LogEvidence::pattern).containsExactly("Timeout", "Other");
        var a = extract(mixed).getFirst().assessment();
        assertThat(a.strength()).isEqualTo(LogEvidence.Strength.STRONG);
        assertThat(a.baseline().count()).isEqualTo(300);
        assertThat(a.observed().count()).isEqualTo(600);
        assertThat(a.baseline().seconds()).isEqualTo(360);
        assertThat(a.observed().serverErrorFraction()).isCloseTo(1.0 / 6, org.assertj.core.data.Offset.offset(1e-10));
    }

    @Test
    void proportionalTrafficGrowthIsContextOnly() {
        var e = extract(replay(STABLE, DOUBLE, 10, 20)).getFirst();
        assertThat(e.supportsRanking()).isFalse();
        assertThat(e.assessment().reason()).contains("нагрузк");
        assertThat(e.assessment().observed().estimatedRequests()).isEqualTo(7200);
        assertThat(e.assessment().observed().linesPerRequest()).isEqualTo(e.assessment().baseline().linesPerRequest());
    }

    @Test
    void risingMeasured5xxSharePreventsLoadOnlyConclusion() {
        var c = replay(STABLE, DOUBLE, 10, 20);
        var points = c.metrics().getLast().points().stream().map(p -> new MetricSeries.Point(p.time(),
                p.time().isBefore(SPLIT) ? 0.1 : 0.3)).toList();
        var metrics = List.of(c.metrics().getFirst(), metric("testserver.error_rate", points));
        var e = extract(new IncidentContext(c.incident(), c.window(), c.graph(), c.scope(), metrics, c.logs())).getFirst();
        assertThat(e.assessment().strength()).isEqualTo(LogEvidence.Strength.STRONG);
    }

    @Test
    void longerObservationAndMissingDenominator() {
        var e = extract(replay(STABLE, new int[]{100,100,100,100,100,100,100,100}, 10, 0)).getFirst();
        assertThat(e.supportsRanking()).isTrue();
        assertThat(e.assessment().observed().seconds()).isEqualTo(480);
        assertThat(e.assessment().observed().perMinute()).isEqualTo(100);
        assertThat(e.assessment().limitation()).contains("только частота");
    }

    @Test
    void stableNoiseIsolatedBurstAndVariableBaselineAreSuppressed() {
        assertThat(extract(replay(STABLE, STABLE, 0, 0))).isEmpty();
        assertThat(extract(replay(STABLE, new int[]{50,50,400,50,50,50}, 0, 0))).isEmpty();
        assertThat(extract(replay(new int[]{0,100,0,100,0,100}, DOUBLE, 0, 0))).isEmpty();
        assertThat(extract(replay(new int[6], new int[6], 0, 0))).isEmpty();
    }

    @Test
    void oneToTwoIsInconclusive() {
        var e = extract(replay(new int[]{0,0,1,0,0,0}, new int[]{0,0,0,2,0,0}, 0, 0)).getFirst();
        assertThat(e.supportsRanking()).isFalse();
        assertThat(e.assessment().reason()).contains("мало повторов");
    }

    @Test
    void criticalRecurrenceAfterPreviousEpisodeUsesOnlyCleanExposure() {
        var c = replay(new int[]{90,90,90,0,0,0}, new int[6], 0, 0);
        var lines = new ArrayList<>(c.logs().getFirst().lines());
        lines.add(new LogSeries.Line(START, "FATAL Timeout", null, null));
        var old = new TimeWindow(c.window().from(), SPLIT.minusSeconds(180));
        var masks = List.of(new EpisodeAnalysis.ContextSignal(UUID.randomUUID(), "api", "api-log", "LOG",
                "Timeout", old, "previous episode", 270));
        var episode = new EpisodeAnalysis(1, List.of(), c.window(), new TimeWindow(c.window().from(), SPLIT),
                new TimeWindow(SPLIT, c.window().to()), List.of(), masks);
        var e = extract(new IncidentContext(c.incident(), c.window(), c.graph(), c.scope(), c.metrics(),
                List.of(logSeries("api", lines)), episode)).getFirst();
        assertThat(e.newInWindow()).isTrue();
        assertThat(e.assessment().strength()).isEqualTo(LogEvidence.Strength.STRONG);
        assertThat(e.assessment().baseline().seconds()).isEqualTo(180);
        assertThat(e.count()).isOne();
    }

    @Test
    void cappedHistoryCannotMakePatternNew() {
        var c = replay(STABLE, DOUBLE, 10, 10);
        var series = c.logs().getFirst();
        var capped = new LogSeries(series.item(), series.lines(), List.of(new TimeWindow(c.window().from(), SPLIT)));
        var e = extract(new IncidentContext(c.incident(), c.window(), c.graph(), c.scope(), c.metrics(), List.of(capped))).getFirst();
        assertThat(e.newInWindow()).isFalse();
        assertThat(e.supportsRanking()).isFalse();
        assertThat(e.assessment().baseline().perMinute()).isNull();
    }
}
