package ru.itmo.advisor.app.coverage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import ru.itmo.advisor.app.coverage.TriggerEvidenceRepository.Evidence;
import ru.itmo.advisor.zabbix.model.ValueType;

/** Условие count(...,#3,"gt"|"lt",порог)=3. Предпросмотр использует тот же тип и порог. */
record TriggerThreshold(boolean rising, BigDecimal value, ValueType type) {
    static final int RUN = 3;
    private static final BigDecimal MAX_UNSIGNED = new BigDecimal("18446744073709551615");

    static Optional<TriggerThreshold> fit(Evidence evidence, ValueType type) {
        boolean rising = evidence.minActual().compareTo(evidence.maxExpected()) > 0;
        if (!rising && evidence.maxActual().compareTo(evidence.minExpected()) >= 0) {
            return Optional.empty();
        }
        var normalEdge = rising ? evidence.maxExpected() : evidence.minExpected();
        var faultEdge = rising ? evidence.minActual() : evidence.maxActual();
        var midpoint = normalEdge.add(faultEdge).divide(BigDecimal.TWO);
        if (type == ValueType.UNSIGNED) {
            midpoint = midpoint.setScale(0, rising ? RoundingMode.FLOOR : RoundingMode.CEILING);
            if (midpoint.signum() < 0 || midpoint.compareTo(MAX_UNSIGNED) > 0) {
                return Optional.empty();
            }
        }
        var threshold = new TriggerThreshold(rising, midpoint.stripTrailingZeros(), type);
        return threshold.matches(faultEdge) && !threshold.matches(normalEdge) ? Optional.of(threshold) : Optional.empty();
    }

    String expression(String host, String key) {
        return "count(/" + host + "/" + key + ",#" + RUN + ",\"" + (rising ? "gt" : "lt")
                + "\",\"" + value.toPlainString() + "\")=" + RUN;
    }

    boolean matches(BigDecimal sample) {
        if (type == ValueType.UNSIGNED) {
            return rising ? sample.compareTo(value) > 0 : sample.compareTo(value) < 0;
        }
        // Точность сравнения Float в функции count() Zabbix 7.0 — DBL_EPSILON.
        double epsilon = Math.ulp(1.0);
        return rising ? sample.doubleValue() > value.doubleValue() + epsilon
                : sample.doubleValue() < value.doubleValue() - epsilon;
    }
}
