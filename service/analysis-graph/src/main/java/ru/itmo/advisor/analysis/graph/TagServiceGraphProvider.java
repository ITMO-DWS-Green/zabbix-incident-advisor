package ru.itmo.advisor.analysis.graph;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.GraphSnapshot.Availability;
import ru.itmo.advisor.domain.model.GraphSnapshot.Confidence;
import ru.itmo.advisor.domain.model.GraphSnapshot.Edge;
import ru.itmo.advisor.domain.model.GraphSnapshot.Finding;
import ru.itmo.advisor.domain.model.GraphSnapshot.Reason;
import ru.itmo.advisor.domain.model.GraphSnapshot.Source;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;

/** Направленные вызовы из конфигурации и наблюдений, доступных на момент разбора. */
public class TagServiceGraphProvider implements ServiceGraphProvider {
    public static final String TAG = "depends_on";
    private static final Duration COINCIDENCE_WINDOW = Duration.ofMinutes(1);
    private static final int MAX_METRIC_PAIRS = 100;

    @Override
    public ServiceGraph build(Input input) {
        Builder builder = new Builder(input);
        builder.readTags();
        for (Call call : input.calls()) {
            if (builder.fresh(call.time())) {
                String peer = endpoint(call.target());
                builder.observe(call.caller(), peer, builder.aliases.getOrDefault(peer, Set.of()),
                        Source.ADDRESSED_LOG, call.time(), "item " + call.itemId() + ", peer " + peer);
            }
        }
        builder.readSpans(input.spans());
        return builder.graph();
    }

    private record Pair(String from, String to) { }
    private record SpanKey(String trace, String span) { }
    private record FindingKey(String host, String target, Source source, Reason reason) { }

    private static final class Builder {
        final Input input;
        final Map<String, Set<String>> aliases = new HashMap<>();
        final Set<String> hosts = new LinkedHashSet<>();
        final Map<String, Set<String>> configured = new HashMap<>();
        final Map<Pair, Edge> edges = new LinkedHashMap<>();
        final Map<FindingKey, Finding> findings = new LinkedHashMap<>();

        Builder(Input input) {
            this.input = input;
        }

        void readTags() {
            if (input.catalog().observedAt() == null || input.catalog().observedAt().isAfter(input.asOf())) {
                return;
            }
            for (HostInfo host : input.catalog().hosts()) {
                hosts.add(host.host());
                alias(host.host(), host.host());
                alias(host.name(), host.host());
                host.addresses().forEach(address -> alias(address, host.host()));
                for (var tag : host.tags()) {
                    if ("service_alias".equals(tag.tag())) {
                        split(tag.value()).forEach(value -> alias(value, host.host()));
                    } else if (TAG.equals(tag.tag())) {
                        configured.computeIfAbsent(host.host(), k -> new LinkedHashSet<>()).addAll(split(tag.value()));
                    }
                }
            }
            configured.forEach((caller, targets) -> targets.forEach(target -> {
                Instant at = input.catalog().observedAt();
                if (hosts.contains(target)) {
                    edges.put(new Pair(caller, target), new Edge(caller, target, Source.HOST_TAG, at,
                            Confidence.HIGH, TAG + "=" + target));
                } else {
                    finding(caller, target, Source.HOST_TAG, at, Reason.UNKNOWN_TARGET,
                            "Техническое имя из depends_on отсутствует в каталоге");
                }
            }));
        }

        void alias(String value, String host) {
            String name = endpoint(value);
            if (!name.isEmpty()) {
                aliases.computeIfAbsent(name, k -> new LinkedHashSet<>()).add(host);
            }
        }

        boolean fresh(Instant time) {
            return !time.isAfter(input.asOf()) && !time.isBefore(input.asOf().minus(OBSERVATION_TTL));
        }

        void readSpans(List<Span> spans) {
            Map<SpanKey, Span> unique = new LinkedHashMap<>();
            Set<SpanKey> ambiguous = new HashSet<>();
            for (Span span : spans) {
                if (!fresh(span.time()) || !hosts.contains(span.host())) {
                    continue;
                }
                SpanKey key = new SpanKey(span.traceId(), span.spanId());
                Span other = unique.putIfAbsent(key, span);
                if (other != null) {
                    if (!other.host().equals(span.host())
                            || !Objects.equals(other.parentSpanId(), span.parentSpanId())) {
                        ambiguous.add(key);
                        finding(span.host(), span.spanId(), Source.PARENT_SPAN, span.time(), Reason.AMBIGUOUS_SPAN,
                                "Несовместимые записи одного span в trace " + span.traceId());
                    } else if (other.time().isBefore(span.time())) {
                        unique.put(key, span);
                    }
                }
            }
            for (var entry : unique.entrySet()) {
                Span child = entry.getValue();
                SpanKey parentKey = new SpanKey(child.traceId(), child.parentSpanId());
                Span parent = unique.get(parentKey);
                if (parent == null || ambiguous.contains(parentKey) || ambiguous.contains(entry.getKey())) {
                    continue;
                }
                Instant at = parent.time().isAfter(child.time()) ? parent.time() : child.time();
                observe(parent.host(), child.host(), Set.of(child.host()), Source.PARENT_SPAN, at,
                        "trace " + child.traceId() + ", spans " + parent.spanId() + " → " + child.spanId()
                                + ", items " + parent.itemId() + ", " + child.itemId());
            }
        }

        void observe(String caller, String peer, Set<String> matches, Source source, Instant at, String evidence) {
            if (!hosts.contains(caller)) {
                return;
            }
            if (matches.size() != 1) {
                String detail = matches.isEmpty() ? "цель не найдена" : String.join(", ", matches.stream().sorted().toList());
                finding(caller, peer, source, at, matches.isEmpty() ? Reason.UNKNOWN_TARGET : Reason.AMBIGUOUS_TARGET,
                        evidence + " — " + detail);
                return;
            }
            String target = matches.iterator().next();
            if (target.equals(caller)) {
                return;
            }
            if (configured.containsKey(caller) && !configured.get(caller).contains(target)) {
                finding(caller, target, source, at, Reason.TAG_CONFLICT, evidence + " — цели нет в depends_on вызывающего");
                return;
            }
            if (!configured.containsKey(caller) && configured.getOrDefault(target, Set.of()).contains(caller)) {
                finding(caller, target, source, at, Reason.TAG_CONFLICT, evidence + " — вручную указано обратное направление");
                return;
            }
            Edge observed = new Edge(caller, target, source, at,
                    source == Source.PARENT_SPAN ? Confidence.HIGH : Confidence.MEDIUM, evidence);
            edges.merge(new Pair(caller, target), observed, (old, next) -> {
                if (old.source() == Source.HOST_TAG) {
                    return old;
                }
                if (old.source() != next.source()) {
                    return old.source() == Source.PARENT_SPAN ? old : next;
                }
                return old.observedAt().isAfter(next.observedAt()) ? old : next;
            });
        }

        void finding(String host, String target, Source source, Instant at, Reason reason, String evidence) {
            Finding next = new Finding(host, target, source, at, Confidence.LOW, reason, evidence);
            findings.merge(new FindingKey(host, target, source, reason), next,
                    (a, b) -> a.observedAt().isAfter(b.observedAt()) ? a : b);
        }

        ServiceGraph graph() {
            Map<String, Set<String>> adjacency = new LinkedHashMap<>();
            hosts.forEach(host -> adjacency.put(host, new LinkedHashSet<>()));
            List<Edge> accepted = edges.values().stream().sorted(Comparator.comparing(Edge::caller)
                    .thenComparing(Edge::target)).toList();
            accepted.forEach(edge -> adjacency.get(edge.caller()).add(edge.target()));
            var limitations = new LinkedHashSet<>(input.limitations());
            if (accepted.isEmpty()) {
                limitations.add("Нет подтверждённых межсервисных вызовов");
            }
            Availability status = accepted.isEmpty() ? Availability.UNAVAILABLE
                    : limitations.isEmpty() && findings.isEmpty() ? Availability.AVAILABLE : Availability.PARTIAL;
            return new ServiceGraph(adjacency, new GraphSnapshot(input.asOf(), input.catalog().observedAt(), status,
                    accepted, List.copyOf(findings.values()), List.copyOf(limitations)));
        }
    }

    private static List<String> split(String value) {
        return value == null ? List.of() : Arrays.stream(value.split(",")).map(String::trim)
                .filter(s -> !s.isEmpty()).toList();
    }

    /** Сравниваем только имя/IP узла; URL, порт и завершающая точка DNS не определяют сервис. */
    private static String endpoint(String value) {
        if (value == null) {
            return "";
        }
        String host = value.trim().toLowerCase(Locale.ROOT);
        int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        host = host.split("[/?#]", 2)[0];
        host = host.substring(host.lastIndexOf('@') + 1);
        if (host.startsWith("[") && host.contains("]")) {
            host = host.substring(1, host.indexOf(']'));
        } else if (host.indexOf(':') == host.lastIndexOf(':')) {
            host = host.replaceFirst(":\\d+$", "");
        }
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }

    @Override
    public GraphSnapshot withMetricCandidates(ServiceGraph graph, List<MetricDeviation> deviations) {
        GraphSnapshot snapshot = graph.snapshot();
        List<MetricDeviation> ordered = deviations.stream().filter(d -> d.startedAt() != null
                        && !d.startedAt().isAfter(snapshot.asOf())
                        && !d.startedAt().isBefore(snapshot.asOf().minus(OBSERVATION_TTL)))
                .sorted(Comparator.comparing(MetricDeviation::startedAt).thenComparing(MetricDeviation::host)).toList();
        var findings = new ArrayList<>(snapshot.findings());
        Set<Pair> seen = new HashSet<>();
        for (int i = 0; i < ordered.size() && seen.size() < MAX_METRIC_PAIRS; i++) {
            var a = ordered.get(i);
            for (int j = i + 1; j < ordered.size() && seen.size() < MAX_METRIC_PAIRS; j++) {
                var b = ordered.get(j);
                if (b.startedAt().isAfter(a.startedAt().plus(COINCIDENCE_WINDOW))) {
                    break;
                }
                if (a.host().equals(b.host()) || graph.dependencies(a.host()).contains(b.host())
                        || graph.dependencies(b.host()).contains(a.host())) {
                    continue;
                }
                Pair pair = a.host().compareTo(b.host()) < 0 ? new Pair(a.host(), b.host()) : new Pair(b.host(), a.host());
                if (seen.add(pair)) {
                    findings.add(new Finding(pair.from(), pair.to(), Source.METRIC_COINCIDENCE, b.startedAt(),
                            Confidence.LOW, Reason.COINCIDENCE, "Близкое начало отклонений: " + a.itemId() + ", " + b.itemId()));
                }
            }
        }
        return new GraphSnapshot(snapshot.asOf(), snapshot.catalogObservedAt(), snapshot.availability(),
                snapshot.edges(), findings, snapshot.limitations());
    }
}
