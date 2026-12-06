package ru.itmo.advisor.domain.model;

import java.time.Instant;

/**
 * Метрика заметно отклонилась от обычного поведения.
 *
 * @param startedAt когда отклонение началось — главный признак для поиска первоисточника
 * @param score     сила отклонения; больше — сильнее
 * @param basis     на чём основана норма: сезонность (неделя/день) или только сырая история (#109)
 */
public record MetricDeviation(String host, String itemId, String metric, String units,
                              double expected, double actual, Instant startedAt, double score,
                              MetricBasis basis) {

    public MetricDeviation {
        basis = basis == null ? MetricBasis.RAW : basis;
    }

    /** Совместимость с вызывающими, которым не нужен признак сезонности — трактуем как {@link MetricBasis#RAW}. */
    public MetricDeviation(String host, String itemId, String metric, String units,
                           double expected, double actual, Instant startedAt, double score) {
        this(host, itemId, metric, units, expected, actual, startedAt, score, MetricBasis.RAW);
    }
}
