package ru.itmo.advisor.analysis.stream;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.LogPattern;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.port.ValueStreamProcessor;

public class NewLogSignatureProcessor implements ValueStreamProcessor {
    private static final Tag LOG_TAG = new Tag("component", "logs");
    private final LogSignatureStore store;

    public NewLogSignatureProcessor(LogSignatureStore store) {
        this.store = store;
    }

    @Override
    public void onValues(List<ItemValue> values) {
        Map<String, Map<String, Instant>> byHost = new TreeMap<>();
        for (ItemValue value : values) {
            if (value == null || value.host() == null || value.host().host() == null || value.host().host().isBlank()
                    || !(value.value() instanceof String text) || !isLog(value)) continue;
            var patterns = byHost.computeIfAbsent(value.host().host(), ignored -> new TreeMap<>());
            String pattern = LogPattern.errorTemplate(text, value.type() == 2 ? value.severity() : 0);
            if (pattern != null && !pattern.isBlank()) {
                patterns.merge(pattern, value.time(), (a, b) -> a.isBefore(b) ? a : b);
            }
        }
        if (!byHost.isEmpty()) store.record(byHost);
    }

    private static boolean isLog(ItemValue value) {
        return value.type() == 2 || (value.type() == 1 || value.type() == 4) && value.itemTags().contains(LOG_TAG);
    }
}
