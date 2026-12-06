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
import ru.itmo.advisor.domain.model.MetricKind;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;

/**
 * #110 — при одинаковом множителе 2× сила доказательства разная: большой объём — сильный сигнал,
 * изменение в пределах шума — слабый. Рост вслед за трафиком различается контрактом на тип метрики
 * {@link MetricKind} (counter/gauge): счётчик, выросший не быстрее опорного счётчика трафика, —
 * объём, а не собственный сбой сервиса (см. boundary-matrix.md).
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

    @Test
    void counterGrowingWithTrafficIsNotAttributedAsOwnFault() {
        // Запросы (счётчик трафика) и ошибки (счётчик) выросли одинаково в 2 раза —
        // рост ошибок следует за трафиком, а не за собственным сбоем сервиса.
        Instant faultStart = START.minusSeconds(90);
        MetricSeries requests = metricSeries("orders", "Запросы", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1000 : 2000) + Math.sin(t.getEpochSecond()) * 20, MetricKind.COUNTER);
        MetricSeries errors = metricSeries("orders", "Ошибки", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 100 : 200) + Math.sin(t.getEpochSecond()) * 2, MetricKind.COUNTER);

        assertThat(detector.detect(context("orders", List.of(requests, errors)))).isEmpty();
    }

    @Test
    void counterGrowingFasterThanTrafficIsAFault() {
        // Ошибки выросли в 5 раз при росте трафика в 2 раза — это уже собственный сбой, а не объём.
        Instant faultStart = START.minusSeconds(90);
        MetricSeries requests = metricSeries("orders", "Запросы", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1000 : 2000) + Math.sin(t.getEpochSecond()) * 20, MetricKind.COUNTER);
        MetricSeries errors = metricSeries("orders", "Ошибки", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 100 : 500) + Math.sin(t.getEpochSecond()) * 2, MetricKind.COUNTER);

        assertThat(detector.detect(context("orders", List.of(requests, errors)))).singleElement()
                .satisfies(d -> assertThat(d.metric()).isEqualTo("Ошибки"));
    }

    @Test
    void gaugeGrowingWithTrafficIsStillAFault() {
        // Датчик (задержка) вырос вместе с трафиком — уровень на запрос вырос, это сбой.
        Instant faultStart = START.minusSeconds(90);
        MetricSeries requests = metricSeries("orders", "Запросы", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1000 : 2000) + Math.sin(t.getEpochSecond()) * 20, MetricKind.COUNTER);
        MetricSeries latency = metricSeries("orders", "Задержка", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 1000 : 2000) + Math.sin(t.getEpochSecond()) * 20);

        assertThat(detector.detect(context("orders", List.of(requests, latency)))).singleElement()
                .satisfies(d -> assertThat(d.metric()).isEqualTo("Задержка"));
    }

    private static IncidentContext context(List<MetricSeries> metrics) {
        return context("database", metrics);
    }

    private static IncidentContext context(String host, List<MetricSeries> metrics) {
        return IncidentFixtures.context(incident(1, host, host + ": проблема", START), WINDOW,
                ServiceGraph.empty(), List.of(host), metrics, List.of());
    }
}
