package ru.itmo.advisor.app.incident;

import java.time.Instant;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Input;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.ValueType;

/**
 * Собирает данные для разбора из Zabbix:
 * сервисы в разборе — хосты проблемы и их соседи по графу; по ним — история числовых и лог-элементов.
 *
 * <p>Лог-элемент — это элемент типа «лог» или любой текстовый с тегом {@code component: logs}.
 */
@Component
public class ZabbixContextSource implements ContextSource {

    private static final Logger log = LoggerFactory.getLogger(ZabbixContextSource.class);

    private final ZabbixApi zabbix;
    private final AdvisorProperties.Analysis cfg;

    private final ZabbixGraphDiscovery graphs;

    public ZabbixContextSource(ZabbixApi zabbix, AdvisorProperties props, ZabbixGraphDiscovery graphs) {
        this.zabbix = zabbix;
        this.cfg = props.analysis();
        this.graphs = graphs;
    }

    @Override
    public Catalog catalog(Instant asOf, boolean historical) {
        return graphs.catalog(asOf, historical);
    }

    @Override
    public Input discover(Catalog catalog, Instant asOf, List<String> incidentHosts) {
        return graphs.discover(catalog, asOf, incidentHosts);
    }

    @Override
    public Input discover(Catalog catalog, Instant asOf, Incident incident) {
        return graphs.discover(catalog, asOf, incident.hostNames(),
                incident.problems().stream().map(p -> p.startedAt()).toList());
    }

    @Override
    public IncidentContext load(Incident incident, ServiceGraph graph, Instant now) {
        return load(incident, graph, now, List.of());
    }

    @Override
    public IncidentContext load(Incident incident, ServiceGraph graph, Instant now, List<Instant> boundaries) {
        Instant end = incident.resolvedAt() != null && incident.resolvedAt().isBefore(now) ? incident.resolvedAt() : now;
        TimeWindow window = new TimeWindow(incident.startedAt().minus(cfg.lookback()), end);

        Set<String> scope = new LinkedHashSet<>();
        for (String host : incident.hostNames()) {
            scope.addAll(graph.neighbourhood(host, cfg.graphDepth()));
        }
        if (scope.isEmpty()) {
            return new IncidentContext(incident, window, graph, List.of(), List.of(), List.of());
        }

        List<String> hostIds = zabbix.hostsByName(scope).stream().map(Host::hostid).toList();
        List<Item> items = hostIds.isEmpty() ? List.of() : limitPerHost(zabbix.items(hostIds));

        Map<String, MonitoredItem> numeric = new LinkedHashMap<>();
        Map<String, MonitoredItem> logs = new LinkedHashMap<>();
        for (Item item : items) {
            MonitoredItem m = toMonitored(item);
            if (item.numeric()) {
                numeric.put(item.itemid(), m);
            } else if (item.logSource()) {
                logs.put(item.itemid(), m);
            }
        }

        Set<String> unavailableTrends = new LinkedHashSet<>();
        var trends = trends(numeric.keySet(), incident.startedAt(), unavailableTrends);
        Instant referenceStart = MetricSeries.referenceBefore(incident.startedAt()).from();
        TimeWindow prior = new TimeWindow(referenceStart.isBefore(window.from()) ? referenceStart : window.from(), window.from());
        Instant symptomStart = IncidentContext.symptomStart(window, incident.startedAt());
        List<MetricSeries> metrics = new ArrayList<>();
        for (ValueType type : List.of(ValueType.FLOAT, ValueType.UNSIGNED)) {
            List<String> ids = idsOf(numeric, items, type);
            if (ids.isEmpty()) {
                continue;
            }
            var reader = new MetricHistoryReader(zabbix, type, cfg.historyLimit());
            var samples = reader.read(ids, window, incident.startedAt(), symptomStart, boundaries);
            samples.forEach((id, data) -> metrics.add(new MetricSeries(numeric.get(id), data.points(window),
                    trends.getOrDefault(id, List.of()), data.points(prior), data.missing, unavailableTrends.contains(id))));
        }

        var logBoundaries = new ArrayList<>(boundaries);
        logBoundaries.add(symptomStart);
        List<LogSeries> logSeries = new ArrayList<>();
        // По одному элементу и самые свежие: у шумного сбоя строк десятки тысяч, общий лимит на все сервисы
        // с начала окна отдал бы только старые строки и не оставил в разборе сам сбой.
        for (ValueType type : List.of(ValueType.LOG, ValueType.TEXT, ValueType.CHAR)) {
            for (String itemId : idsOf(logs, items, type)) {
                List<TimeWindow> missing = new ArrayList<>();
                List<HistoryRecord> records = history(window, logBoundaries, (from, till) -> {
                    var rows = zabbix.latestHistory(type, List.of(itemId), from, till, cfg.historyLimit());
                    if (rows.size() >= cfg.historyLimit()) {
                        // history.get sorts by whole seconds. The oldest returned second can be partial.
                        long oldest = rows.stream().mapToLong(HistoryRecord::clock).min().orElseThrow();
                        Instant incompleteUntil = Instant.ofEpochSecond(oldest + 1);
                        Instant sliceEnd = till.isBefore(window.to()) ? till.plusNanos(1) : window.to();
                        if (incompleteUntil.isAfter(sliceEnd)) incompleteUntil = sliceEnd;
                        if (from.isBefore(incompleteUntil)) missing.add(new TimeWindow(from, incompleteUntil));
                    }
                    return rows;
                }, missing::clear);
                if (!records.isEmpty()) {
                    logSeries.add(new LogSeries(logs.get(itemId),
                            records.stream().map(r -> new LogSeries.Line(time(r), r.value(), r.severity(), r.source()))
                                    .toList(), missing));
                }
            }
        }

        return new IncidentContext(incident, window, graph, List.copyOf(scope), metrics, logSeries);
    }

    /** Шум прошлого эпизода не должен израсходовать лимит записей для нормы и следующего сбоя. */
    private List<HistoryRecord> history(TimeWindow window, List<Instant> boundaries,
                                        BiFunction<Instant, Instant, List<HistoryRecord>> fetch, Runnable beforeRefetch) {
        List<HistoryRecord> first = fetch.apply(window.from(), window.to());
        var cuts = boundaries.stream().filter(t -> t.isAfter(window.from()) && t.isBefore(window.to())).distinct().sorted().toList();
        if (first.size() < cfg.historyLimit() || cuts.isEmpty()) {
            return first.stream().filter(r -> window.contains(time(r))).toList();
        }
        beforeRefetch.run();
        List<HistoryRecord> result = new ArrayList<>();
        Instant from = window.from();
        for (Instant to : java.util.stream.Stream.concat(cuts.stream(), java.util.stream.Stream.of(window.to())).toList()) {
            TimeWindow slice = new TimeWindow(from, to);
            fetch.apply(from, to.minusNanos(1)).stream().filter(r -> slice.contains(time(r))).forEach(result::add);
            from = to;
        }
        return result;
    }

    private Map<String, List<MetricSeries.HourlyTrend>> trends(Set<String> ids, Instant startedAt,
                                                               Set<String> unavailable) {
        Map<String, List<MetricSeries.HourlyTrend>> result = new LinkedHashMap<>();
        // Only fully completed hours before the same five-minute lead used by the detector.
        Instant end = startedAt.minus(IncidentContext.MAX_TRIGGER_LEAD).truncatedTo(ChronoUnit.HOURS);
        List<String> ordered = List.copyOf(ids);
        // Bound each response: at most 20 items × 28 days × 24 hourly records.
        for (int offset = 0; offset < ordered.size(); offset += 20) {
            List<String> batch = ordered.subList(offset, Math.min(offset + 20, ordered.size()));
            try {
                for (var t : zabbix.trends(batch, end.minus(Duration.ofDays(28)), end.minusSeconds(1))) {
                    if (batch.contains(t.itemid())) {
                        result.computeIfAbsent(t.itemid(), k -> new ArrayList<>()).add(new MetricSeries.HourlyTrend(
                                Instant.ofEpochSecond(t.clock()), t.num(), t.min(), t.avg(), t.max()));
                    }
                }
            } catch (ZabbixApiException ex) {
                log.warn("Часовые тренды недоступны для {} элементов: {}", batch.size(), ex.getMessage());
                unavailable.addAll(batch);
            }
        }
        return result;
    }

    private List<Item> limitPerHost(List<Item> items) {
        // The derived alarm is already represented by its inputs and should not consume an evidence slot.
        Map<String, List<Item>> byHost = items.stream()
                .filter(item -> !item.baselineOutput() && !ServiceAnomalyProcessor.SCORE_KEY.equals(item.key()))
                .collect(Collectors.groupingBy(Item::hostid, LinkedHashMap::new, Collectors.toList()));
        return byHost.values().stream().flatMap(l -> l.stream().limit(cfg.maxItemsPerHost())).toList();
    }

    private static MonitoredItem toMonitored(Item item) {
        String host = item.hosts().isEmpty() ? item.hostid() : item.hosts().get(0).host();
        return new MonitoredItem(item.itemid(), host, item.name(), item.key(), item.valueType(), item.units(),
                item.tags().stream().map(t -> new Tag(t.tag(), t.value())).toList());
    }

    private static List<String> idsOf(Map<String, MonitoredItem> selected, List<Item> items, ValueType type) {
        return items.stream().filter(i -> selected.containsKey(i.itemid()) && i.type() == type)
                .map(Item::itemid).toList();
    }

    private static Instant time(HistoryRecord r) {
        return Instant.ofEpochSecond(r.clock(), r.ns());
    }
}
