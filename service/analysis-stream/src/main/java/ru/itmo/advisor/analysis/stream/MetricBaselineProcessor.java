package ru.itmo.advisor.analysis.stream;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.function.Consumer;
import java.util.function.Function;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.port.ValueStreamProcessor;

/** Публикует норму и разность в единицах исходной метрики с тем же временем измерения. */
public final class MetricBaselineProcessor implements ValueStreamProcessor {
    public record Model(String normId, String deviationId, Function<Instant, OptionalDouble> forecast) { }
    public record Reading(String itemId, Instant time, double value) { }

    private record Catalog(Instant activeSince, Map<String, Model> current, Map<String, Model> previous) {
        Model model(String itemId, Instant time) {
            if (previous != null && time.isBefore(activeSince)) return previous.get(itemId);
            return current.get(itemId);
        }
    }

    private final Consumer<List<Reading>> publish;
    private volatile Catalog catalog;

    public MetricBaselineProcessor(Consumer<List<Reading>> publish) {
        this.publish = publish;
    }

    /** Запоздавший пакет или повтор на границе обновления получает прежний прогноз. */
    public void replaceModels(Instant activeSince, Map<String, Model> refreshed) {
        var old = catalog;
        catalog = new Catalog(activeSince, Map.copyOf(refreshed), old == null ? null : old.current());
    }

    @Override
    public void onValues(List<ItemValue> values) {
        var snapshot = catalog;
        if (snapshot == null) return;
        List<Reading> output = new ArrayList<>();
        for (var value : values) {
            if (value == null || !value.numeric() || value.clock() < 0 || value.clock() > 0xffff_ffffL
                    || value.ns() < 0 || value.ns() >= 1_000_000_000
                    || value.itemTags().stream().noneMatch(tag -> tag != null && "advisor".equals(tag.tag()))) {
                continue;
            }
            Instant time = value.time();
            var model = snapshot.model(Long.toString(value.itemid()), time);
            if (model == null) continue;
            double actual;
            try {
                actual = value.asDouble();
            } catch (NumberFormatException ignored) {
                continue;
            }
            var expected = model.forecast().apply(time);
            if (expected.isEmpty()) continue;
            double norm = expected.getAsDouble();
            double delta = actual - norm;
            if (Double.isFinite(norm) && Double.isFinite(delta)) {
                output.add(new Reading(model.normId(), time, norm));
                output.add(new Reading(model.deviationId(), time, delta));
            }
        }
        if (!output.isEmpty()) publish.accept(output);
    }
}
