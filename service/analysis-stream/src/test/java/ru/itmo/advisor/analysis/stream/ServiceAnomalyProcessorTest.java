package ru.itmo.advisor.analysis.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.Tag;

class ServiceAnomalyProcessorTest {
    private static final long START = 1_800_000_000;
    private static final List<Tag> INPUT = List.of(new Tag("advisor.model", "service"));
    private final ServiceAnomalyProcessor processor = new ServiceAnomalyProcessor(
            Clock.fixed(Instant.ofEpochSecond(START + 100), ZoneOffset.UTC));

    @Test
    void detectsAnUnseenCombinationOfIndividuallyNormalValues() {
        var model = new ServiceMetricModel();
        for (int i = 0; i < 16; i++) {
            double v = i % 2 == 0 ? 1 : 10;
            model.observe(Map.of(1L, v, 2L, v));
        }
        assertThat(model.observe(Map.of(1L, 10.0, 2L, 10.0))).hasValue(0);
        for (int i = 0; i < 70; i++) {
            assertThat(model.observe(Map.of(1L, 1.0, 2L, 10.0)).orElseThrow())
                    .isGreaterThan(ServiceMetricModel.THRESHOLD);
        }
        assertThat(model.observe(Map.of(1L, 1.0, 2L, 1.0))).hasValue(0);
    }

    @Test
    void onlyFinalizedWindowsOfTheSameHostCountAndDeliveryCanBeRetried() {
        List<ItemValue> rows = new ArrayList<>();
        for (int i = 0; i < 13; i++) {
            for (String host : List.of("orders", "database")) {
                rows.add(sample(host, 1, i, 0, "10.0", INPUT, 0));
                rows.add(sample(host, 2, i, 0, 200, INPUT, 3));
            }
        }
        rows.add(sample("database", 2, 12, 2, 500, INPUT, 3));
        rows.add(sample("database", 2, 12, 1, 200, INPUT, 3));
        rows.add(sample("orders", 1, 12, 3, 5000, List.of(), 0));  // derived output / unrelated item
        rows.add(sample("orders", 1, 12, 9, 5000,
                List.of(INPUT.getFirst(), new Tag("advisor.output", "anomaly")), 0));
        rows.add(sample("orders", 1, 12, 4, "NaN", INPUT, 0));
        rows.add(sample("orders", 1, 12, 5, "invalid", INPUT, 0));
        rows.add(sample("orders", 1, 12, 6, 5000, INPUT, 2));
        rows.add(sample("orders", 1, 19, 0, 5000, INPUT, 0)); // open window
        rows.add(sample("orders", 2, 19, 0, 5000, INPUT, 3));
        Collections.reverse(rows);
        for (var row : rows) processor.onValues(List.of(row));
        processor.onValues(rows);

        var scores = processor.ready();
        assertThat(scores).hasSize(2).allMatch(s -> s.clock() == START + 64);
        var orders = scores.stream().filter(s -> s.host().equals("orders")).findFirst().orElseThrow();
        assertThat(orders.value()).isZero();
        var database = scores.stream().filter(s -> s.host().equals("database")).findFirst().orElseThrow();
        assertThat(database.value()).isGreaterThan(4);
        processor.acknowledge(orders);
        processor.onValues(rows);
        assertThat(processor.ready()).containsExactly(database);
        processor.acknowledge(database);
        assertThat(processor.ready()).isEmpty();
    }

    @Test
    void missingMetricsDoNotBecomeZeroOrTrainASingleItemDetector() {
        var model = new ServiceMetricModel();
        for (int i = 0; i < 12; i++) {
            assertThat(model.observe(Map.of(1L, 1.0, 2L, 9.0, 3L, 8.0))).isEmpty();
        }
        assertThat(model.observe(Map.of(1L, 0.0))).isEmpty();
        assertThat(model.observe(Map.of(2L, 9.0, 3L, 8.0))).hasValue(0);
        assertThat(model.observe(Map.of(2L, 9.0, 4L, 8.0))).isEmpty();
    }

    private static ItemValue sample(String host, long item, int window, long ns, Object value,
                                    List<Tag> tags, int type) {
        return new ItemValue(new HostRef(host, host), List.of(), tags, item, "metric",
                START + 5L * window, ns, value, type);
    }
}
