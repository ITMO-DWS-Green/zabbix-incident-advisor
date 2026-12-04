package ru.itmo.advisor.domain.port;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Tag;

public interface ServiceGraphProvider {
    Duration OBSERVATION_TTL = Duration.ofMinutes(15);

    ServiceGraph build(Input input);

    /** Добавляет совпадения метрик для проверки уже после выбора области разбора. */
    GraphSnapshot withMetricCandidates(ServiceGraph graph, List<MetricDeviation> deviations);

    default ServiceGraph build(List<HostInfo> hosts) {
        Instant now = Instant.now();
        return build(new Input(now, new Catalog(now, hosts), List.of(), List.of(), List.of()));
    }

    record HostInfo(String host, String name, List<Tag> tags, List<String> groups,
                    String id, List<String> addresses) {
        public HostInfo {
            tags = List.copyOf(tags);
            groups = List.copyOf(groups);
            addresses = List.copyOf(addresses);
        }

        public HostInfo(String host, String name, List<Tag> tags, List<String> groups) {
            this(host, name, tags, groups, null, List.of());
        }
    }

    record Catalog(Instant observedAt, List<HostInfo> hosts) {
        public Catalog {
            hosts = List.copyOf(hosts);
        }
    }
    record Call(String caller, String target, Instant time, String itemId) { }
    record Span(String host, String traceId, String spanId, String parentSpanId, Instant time, String itemId) { }
    record Input(Instant asOf, Catalog catalog, List<Call> calls, List<Span> spans, List<String> limitations) { }
}
