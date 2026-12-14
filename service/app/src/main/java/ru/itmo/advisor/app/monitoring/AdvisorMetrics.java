package ru.itmo.advisor.app.monitoring;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.domain.model.ZabbixEvent;

/** Только агрегаты для HTTP-агента Zabbix, без содержимого инцидентов и меток хостов. */
@Component
@Endpoint(id = "advisor")
public class AdvisorMetrics {
    private final Timer delivery;
    private final Timer analysis;
    private final Counter errors;

    public AdvisorMetrics(MeterRegistry registry) {
        delivery = registry.timer("advisor.connector.delay");
        analysis = registry.timer("advisor.analysis.duration");
        errors = registry.counter("advisor.analysis.errors");
    }

    public void accepted(List<ZabbixEvent> events, Instant receivedAt) {
        for (var event : events) {
            Duration delay = Duration.between(event.time(), receivedAt);
            delivery.record(delay.isNegative() ? Duration.ZERO : delay);
        }
    }

    public void completed(long elapsedNanos) {
        analysis.record(elapsedNanos, TimeUnit.NANOSECONDS);
    }

    public void failed() {
        errors.increment();
    }

    @ReadOperation
    public Snapshot snapshot() {
        return new Snapshot(delivery.count(), analysis.count(), (long) errors.count(),
                analysis.max(TimeUnit.SECONDS), delivery.max(TimeUnit.SECONDS));
    }

    public record Snapshot(long events, long analyses, long errors, double analysisMaxSeconds,
                           double connectorMaxSeconds) {}
}
