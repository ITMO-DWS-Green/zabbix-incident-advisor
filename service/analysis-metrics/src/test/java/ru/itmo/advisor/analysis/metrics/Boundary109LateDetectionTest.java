package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.metricSeries;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;

/**
 * #109 — позднее обнаружение. Сбой открыт давно (например, 48 ч), поэтому чистой базовой линии
 * в окне разбора нет. Детектор не должен выдумывать ложный переход по зашумлённой базе; в итоге
 * разбор честно сообщает «недостаточно данных» (AnswerKind.INSUFFICIENT_DATA), а не ложный источник.
 */
class Boundary109LateDetectionTest {

    private final RobustDeviationDetector detector = new RobustDeviationDetector();

    @Test
    void contaminatedBaselineWithoutCleanHistoryYieldsNoFalseDeviation() {
        // Всё окно 400 — чистой истории нет, сбой начался раньше окна.
        MetricSeries flat = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10), t -> 400.0);

        assertThat(detector.detect(context(List.of(flat)))).isEmpty();
    }

    private static IncidentContext context(List<MetricSeries> metrics) {
        return IncidentFixtures.context(incident(1, "database", "database: высокая задержка", START), WINDOW,
                ServiceGraph.empty(), List.of("database"), metrics, List.of());
    }
}
