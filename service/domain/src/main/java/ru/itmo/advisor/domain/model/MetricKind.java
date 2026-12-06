package ru.itmo.advisor.domain.model;

import java.util.Locale;

/** The unit and item metadata describe the observation independently of the monitored service. */
public enum MetricKind {
    DEMAND, LATENCY, ERROR_FRACTION, ERROR_PERCENT, OTHER, COUNTER, GAUGE;

    public static MetricKind of(MonitoredItem item) {
        for (var tag : item.tags()) {
            if (!"advisor.metric".equals(tag.tag())) continue;
            var kind = switch (tag.value()) {
                case "demand" -> DEMAND;
                case "latency" -> LATENCY;
                case "error_fraction" -> ERROR_FRACTION;
                case "error_percent" -> ERROR_PERCENT;
                default -> OTHER;
            };
            if (kind != OTHER) return kind;
        }
        // Compatibility with already provisioned items.
        return switch (item.key()) {
            case "testserver.rps" -> DEMAND;
            case "testserver.latency" -> LATENCY;
            case "testserver.error_rate", "testserver.client_error_rate" -> ERROR_FRACTION;
            default -> fromUnits(item.units());
        };
    }

    public static MetricKind fromUnits(String units) {
        return switch (units == null ? "" : units.strip().toLowerCase(Locale.ROOT)) {
            case "rps", "req/s", "requests/s", "requests/sec" -> DEMAND;
            case "ms", "s", "µs", "us", "ns" -> LATENCY;
            default -> OTHER;
        };
    }

    public double boundExpected(double value) {
        return switch (this) {
            case DEMAND, LATENCY -> Math.max(0, value);
            case ERROR_FRACTION -> Math.max(0, Math.min(1, value));
            case ERROR_PERCENT -> Math.max(0, Math.min(100, value));
            case OTHER, COUNTER, GAUGE -> value;
        };
    }

    public boolean supportsFailure(double before, double after) {
        if (this == DEMAND || before != boundExpected(before) || after != boundExpected(after)) return false;
        return this == OTHER || this == GAUGE || after > before;
    }
}
