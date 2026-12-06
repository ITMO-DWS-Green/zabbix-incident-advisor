package ru.itmo.advisor.analysis.stream;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.Tag;

class NewLogSignatureProcessorTest {
    private final List<Map<String, Map<String, Instant>>> batches = new ArrayList<>();
    private final NewLogSignatureProcessor processor = new NewLogSignatureProcessor(new LogSignatureStore() {
        public void record(Map<String, Map<String, Instant>> byHost) { batches.add(byHost); }
        public Map<String, Long> counts(Instant after, Instant through) { throw new UnsupportedOperationException(); }
    });

    @Test
    void normalizesLogItemsPerTechnicalHostAndKeepsEarliestCollectionTime() {
        processor.onValues(List.of(
                item("db", 2, 20, "2026-12-01 10:11:12.123 ERROR [db] [abc] Logger - Timeout on order 45", 0),
                item("db", 4, 10, "ERROR Timeout on order 123", 0, new Tag("component", "logs")),
                item("api", 1, 21, "CRITICAL Timeout on order 7", 0, new Tag("component", "logs")),
                item("db", 2, 22, "Disk 7 full", 4)));
        assertThat(batches).containsExactly(Map.of(
                "db", Map.of("Timeout on order <N>", Instant.ofEpochSecond(10), "Disk <N> full", Instant.ofEpochSecond(22)),
                "api", Map.of("Timeout on order <N>", Instant.ofEpochSecond(21))));
    }

    @Test
    void ignoresNoiseAndNonLogItemsIncludingTheOutputMetric() {
        processor.onValues(List.of(
                item("healthy", 2, 10, "INFO no ERROR in recent requests", 0),
                item("healthy", 2, 11, "WARN retries on order 9", 0),
                item("healthy", 2, 12, "requests with ERROR budget remaining", 0),
                item("healthy", 2, 13, "ERROR budget", 1),
                item("other", 4, 14, "ERROR ordinary text item", 0),
                item("other", 3, 15, "3", 0, new Tag("advisor", "stream"))));
        assertThat(batches).containsExactly(Map.of("healthy", Map.of()));
    }

    private static ItemValue item(String host, int type, long clock, String text, int severity, Tag... tags) {
        return new ItemValue(new HostRef(host, "Same visible name"), List.of(), List.of(tags),
                100 + type, "item", clock, 0, text, type, severity);
    }
}
