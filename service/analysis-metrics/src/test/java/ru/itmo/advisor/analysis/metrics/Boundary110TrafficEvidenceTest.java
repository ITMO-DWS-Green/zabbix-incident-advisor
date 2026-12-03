package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.metricSeries;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;

/**
 * #110 — при одинаковом множителе 2× сила доказательства разная: большой объём — сильный сигнал,
 * изменение в пределах шума — слабый. Рост вслед за трафиком требует контракта на тип метрики
 * (counter/gauge) или корреляцию с трафиком и пока не покрыт (см. boundary-matrix.md).
 */
class Boundary110TrafficEvidenceTest {

    private final RobustDeviationDetector detector = new RobustDeviationDetector();

    @Test
    void sameTwoXMultiplierGivesDifferentEvidenceStrength() {
        Instant faultStart = START.minusSeconds(90);
        MetricSeries large = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1000 : 2000) + Math.sin(t.getEpochSecond()) * 20);
        MetricSeries small = metricSeries("orders", "Счётчик", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1 : 2) + Math.sin(t.getEpochSecond()) * 1.0);

        var largeDeviations = detector.detect(context(List.of(large)));
        var smallDeviations = detector.detect(context(List.of(small)));

        assertThat(largeDeviations).singleElement().satisfies(d -> {
            assertThat(d.host()).isEqualTo("database");
            assertThat(d.score()).isGreaterThan(10);
        });
        assertThat(smallDeviations).isEmpty();
    }

    private static IncidentContext context(List<MetricSeries> metrics) {
        return IncidentFixtures.context(incident(1, "database", "database: высокая задержка", START), WINDOW,
                ServiceGraph.empty(), List.of("database"), metrics, List.of());
    }
}
