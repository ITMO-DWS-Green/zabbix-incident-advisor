package ru.itmo.advisor.app.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;

class AnomalyPlaybookReplayTest {
    private static final List<Tag> INPUT = List.of(new Tag("advisor.model", "service"));
    private static final List<String> FEATURES = List.of("requests", "5xx", "4xx", "latency_ms", "cpu_cores",
            "heap_bytes", "errors_per_second", "recent_start");
    private record Trace(String playbook, String host) { }
    private record Row(long clock, Map<Long, Double> vector, String health) {
        long end() { return clock - Math.floorMod(clock, 5) + 4; }
    }
    private record Label(String type, long start, long end) {
        boolean covers(long second) { return start <= second * 1000 && second * 1000 < end; }
    }
    private record Observation(long time, Double score, boolean group, boolean perItem, boolean nativeAlarm) { }

    @Test
    void compareDetectorsWithTheFaultReporterLabels() throws Exception {
        Map<Trace, List<Row>> traces = new LinkedHashMap<>();
        for (String[] cells : csv("measurements")) {
            Map<Long, Double> point = new HashMap<>();
            for (int i = 0; i < FEATURES.size(); i++) {
                if (!cells[3 + i].isEmpty()) point.put((long) i, Double.parseDouble(cells[3 + i]));
            }
            traces.computeIfAbsent(new Trace(cells[0], cells[1]), unused -> new ArrayList<>())
                    .add(new Row(Long.parseLong(cells[2]), point, cells[11]));
        }
        Map<Trace, List<Label>> labels = new HashMap<>();
        for (String[] cells : csv("labels")) {
            labels.computeIfAbsent(new Trace(cells[0], cells[1]), unused -> new ArrayList<>())
                    .add(new Label(cells[2], Long.parseLong(cells[3]), Long.parseLong(cells[4])));
        }
        var scenarios = labels.values().stream().flatMap(List::stream).map(Label::type).toList();
        assertThat(scenarios).hasSize(13).contains("ERRORS_5XX", "ERRORS_4XX", "LATENCY", "HANG",
                "UNAVAILABLE", "CRASH", "CPU_LOAD", "MEMORY_LEAK", "LOG_FLOOD");
        assertThat(traces.keySet()).containsExactlyInAnyOrderElementsOf(labels.keySet());
        int[][] counts = new int[3][4];  // TP, FP, FN, TN, one decision per five-second window
        for (var entry : traces.entrySet()) {
            Trace trace = entry.getKey();
            List<Label> faults = labels.getOrDefault(trace, List.of());
            List<Observation> decisions = replay(trace, entry.getValue());
            for (var sample : decisions) {
                boolean actual = faults.stream().anyMatch(f -> f.covers(sample.time));
                count(counts[0], actual, sample.group);
                count(counts[1], actual, sample.perItem);
                count(counts[2], actual, sample.nativeAlarm);
            }
            long firstFault = labels.entrySet().stream().filter(e -> e.getKey().playbook.equals(trace.playbook))
                    .flatMap(e -> e.getValue().stream()).mapToLong(Label::start).min().orElseThrow();
            var before = decisions.stream().filter(s -> s.score != null && s.time * 1000 < firstFault
                    && s.time * 1000 >= firstFault - 60000).mapToDouble(s -> s.score).sorted().toArray();
            assertThat(before).as("healthy reference before %s", trace).hasSizeGreaterThanOrEqualTo(6);
            double normal = (before[(before.length - 1) / 2] + before[before.length / 2]) / 2;
            for (var fault : faults) {
                var during = decisions.stream().filter(s -> fault.covers(s.time)).toList();
                double peak = during.stream().filter(s -> s.score != null).mapToDouble(s -> s.score).max().orElseThrow();
                System.out.printf(java.util.Locale.ROOT, "%s %s %s normal=%.2f peak=%.2f alarm=%b/%b/%b%n",
                        trace.playbook, trace.host, fault.type, normal, peak, during.stream().anyMatch(Observation::group),
                        during.stream().anyMatch(Observation::perItem), during.stream().anyMatch(Observation::nativeAlarm));
                assertThat(during).as("group trigger during %s on %s", fault.type, trace)
                        .anyMatch(Observation::group);
                assertThat(peak).as("%s %s on %s", trace.playbook, fault.type, trace.host).isGreaterThan(normal);
            }
        }
        for (int i = 0; i < counts.length; i++) {
            System.out.printf("%s TP/FP/FN/TN %s%n", List.of("group", "per-item", "native").get(i),
                    Arrays.toString(counts[i]));
        }
    }

    private static List<Observation> replay(Trace trace, List<Row> rows) {
        var clock = mock(Clock.class);
        var now = new AtomicLong();
        when(clock.instant()).thenAnswer(unused -> Instant.ofEpochSecond(now.get()));
        var processor = new ServiceAnomalyProcessor(clock);
        var scores = new HashMap<Long, Double>();
        var host = new HostRef(trace.host, trace.host);
        for (var row : rows) {
            now.set(row.clock);
            processor.onValues(row.vector.entrySet().stream().map(e -> new ItemValue(host, List.of(), INPUT,
                    e.getKey() + 1, FEATURES.get(e.getKey().intValue()), row.clock, 0, e.getValue(), 0)).toList());
            collect(processor, scores);
        }
        now.addAndGet(20);
        while (collect(processor, scores)) { /* publish the remaining complete windows */ }

        var decisions = new ArrayList<Observation>();
        double previous = Double.NaN;
        boolean groupAlarm = false;
        long lastHealth = 0;
        String health = "";
        var detector = new RobustDeviationDetector();
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            // The stand checks health every ten seconds; the other inputs arrive every five.
            if (i % 2 == 0 && !row.health.isEmpty()) {
                health = row.health;
                lastHealth = row.clock;
            }
            Double score = scores.get(row.end());
            if (score != null) {
                groupAlarm = score > 4 && previous > 4;
                previous = score;
            }
            if (row.clock - rows.getFirst().clock < 60) continue;
            var history = rows.subList(0, i + 1).stream().filter(r -> r.clock > row.clock - 315).toList();
            var minute = history.stream().filter(r -> r.clock > row.clock - 60).toList();
            boolean nativeAlarm = health.equals("DOWN") || row.clock - lastHealth >= 60
                    || average(minute, 1) > 0.1 || average(minute, 2) > 0.2 || average(minute, 3) > 1000;
            decisions.add(new Observation(row.end(), score, groupAlarm, perItem(detector, history, row, trace.host), nativeAlarm));
        }
        return decisions;
    }

    private static boolean collect(ServiceAnomalyProcessor processor, Map<Long, Double> scores) {
        var ready = processor.ready();
        ready.forEach(s -> {
            scores.put(s.clock(), s.value());
            processor.acknowledge(s);
        });
        return !ready.isEmpty();
    }

    private static boolean perItem(RobustDeviationDetector detector, List<Row> history, Row last, String host) {
        Instant end = Instant.ofEpochSecond(last.clock + 1);
        var window = new TimeWindow(end.minusSeconds(315), end);
        var series = new ArrayList<MetricSeries>();
        for (int i = 0; i < FEATURES.size(); i++) {
            long id = i;
            var item = new MonitoredItem(Long.toString(id + 1), host, FEATURES.get(i), FEATURES.get(i), 0, "", INPUT);
            var points = history.stream().filter(r -> r.vector.containsKey(id))
                    .map(r -> new MetricSeries.Point(Instant.ofEpochSecond(r.clock), r.vector.get(id))).toList();
            series.add(new MetricSeries(item, points));
        }
        // A 15-second confirmation window contains the three observations required by the detector.
        return !detector.detect(series, window, end.minusSeconds(15)).isEmpty();
    }

    private static double average(List<Row> rows, long id) {
        return rows.stream().map(r -> r.vector.get(id)).filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
    }

    private static void count(int[] counters, boolean actual, boolean alarm) {
        int column = alarm ? 0 : 2;
        if (!actual) column++;
        counters[column]++;
    }

    private static List<String[]> csv(String name) throws Exception {
        try (var reader = new BufferedReader(new InputStreamReader(Objects.requireNonNull(
                AnomalyPlaybookReplayTest.class.getResourceAsStream("/anomaly-playbooks/" + name + ".csv")),
                StandardCharsets.UTF_8))) {
            return reader.lines().skip(1).map(s -> s.split(",", -1)).toList();
        }
    }
}
