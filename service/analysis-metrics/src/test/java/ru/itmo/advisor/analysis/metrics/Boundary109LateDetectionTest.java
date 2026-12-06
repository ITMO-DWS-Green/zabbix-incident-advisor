package ru.itmo.advisor.analysis.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.metricSeries;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.fixtures.IncidentFixtures;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.MetricBasis;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;

/** Отложенные примеры #113. При позднем триггере локальное окно может целиком содержать сбой. */
class Boundary109LateDetectionTest {

    private final RobustDeviationDetector detector = new RobustDeviationDetector();

    @Test
    void contaminatedBaselineWithoutCleanHistoryYieldsNoFalseDeviation() {
        // Всё окно 400 — чистой истории нет, сбой начался раньше окна.
        MetricSeries flat = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10), t -> 400.0);

        var result = detector.assess(context(List.of(flat)));
        assertThat(result.deviations()).isEmpty();
        assertThat(result.assessments().getFirst().status()).isEqualTo(MetricAssessment.Status.INSUFFICIENT_DATA);
    }

    @Test
    void oldFaultDetectedFromSeasonalityWhenWindowIsPolluted() {
        // Сбой начался 48 ч назад: окно целиком 400, но сезонная норма ~100 видна по длинной истории.
        Instant faultStart = START.minus(Duration.ofHours(48));
        MetricSeries flat = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10), t -> 400.0);
        MetricSeries series = new MetricSeries(flat.item(), flat.points(), hourlyTrends(faultStart));

        var result = detector.assess(context(List.of(series)));
        assertThat(result.assessments().getFirst().onsetResolution()).isEqualTo(MetricAssessment.Resolution.HOUR);
        assertThat(result.deviations()).singleElement().satisfies(d -> {
            assertThat(d.host()).isEqualTo("database");
            assertThat(d.expected()).isCloseTo(100, within(1.0));
            assertThat(d.actual()).isCloseTo(400, within(1.0));
            assertThat(d.startedAt()).isEqualTo(faultStart);
            assertThat(d.basis()).isNotEqualTo(MetricBasis.RAW);
        });
    }

    @Test
    void deviationWithoutTrendsReportsRawBasis() {
        // Трендов нет — норма только из сырой истории; это видно в результате, а не выдаётся за чистый ответ.
        Instant faultStart = START.minusSeconds(90);
        MetricSeries latency = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 100 : 400) + Math.sin(t.getEpochSecond()) * 2);

        assertThat(detector.detect(context(List.of(latency)))).singleElement()
                .satisfies(d -> assertThat(d.basis()).isEqualTo(MetricBasis.RAW));
    }

    @Test
    void deviationWithOnlyDailySeasonalityReportsDailyBasis() {
        // 10 дней часовых трендов дают дневную сезонность, но недостаточны для недельной.
        Instant faultStart = START.minusSeconds(90);
        MetricSeries fault = metricSeries("database", "Задержка", WINDOW, Duration.ofSeconds(10),
                t -> (t.isBefore(faultStart) ? 100 : 400) + Math.sin(t.getEpochSecond()) * 2);
        MetricSeries series = new MetricSeries(fault.item(), fault.points(), flatDailyTrends(10));

        assertThat(detector.detect(context(List.of(series)))).singleElement()
                .satisfies(d -> assertThat(d.basis()).isEqualTo(MetricBasis.DAILY));
    }

    /** 28 дней часовых трендов: норма 100, всё после {@code faultStart} — сбой 400. */
    private static List<MetricSeries.HourlyTrend> hourlyTrends(Instant faultStart) {
        List<MetricSeries.HourlyTrend> trends = new ArrayList<>();
        for (Instant hour = START.minus(Duration.ofDays(28)).truncatedTo(ChronoUnit.HOURS);
             hour.isBefore(START.minusSeconds(300));
             hour = hour.plus(Duration.ofHours(1))) {
            double v = hour.isBefore(faultStart) ? 100 : 400;
            trends.add(new MetricSeries.HourlyTrend(hour, 60, v, v, v));
        }
        return trends;
    }

    /** {@code days} дней плоских часовых трендов (значение 100) — дневная сезонность без недельной. */
    private static List<MetricSeries.HourlyTrend> flatDailyTrends(int days) {
        List<MetricSeries.HourlyTrend> trends = new ArrayList<>();
        for (int day = 1; day <= days; day++) {
            for (int hour = 0; hour < 24; hour++) {
                Instant start = START.minus(Duration.ofDays(day)).truncatedTo(ChronoUnit.DAYS)
                        .plus(Duration.ofHours(hour));
                trends.add(new MetricSeries.HourlyTrend(start, 60, 100, 100, 100));
            }
        }
        return trends;
    }

    private static IncidentContext context(List<MetricSeries> metrics) {
        return IncidentFixtures.context(incident(1, "database", "database: высокая задержка", START), WINDOW,
                ServiceGraph.empty(), List.of("database"), metrics, List.of());
    }
}
