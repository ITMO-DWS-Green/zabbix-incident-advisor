package ru.itmo.advisor.app.incident;

import ru.itmo.advisor.analysis.graph.LogServiceGraphProvider.Targets;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashSet;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Input;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.Item;

@Component
public class ZabbixGraphDiscovery {
    private static final Logger LOG = LoggerFactory.getLogger(ZabbixGraphDiscovery.class);
    static final int MAX_HOSTS = 32;
    static final int MAX_ITEMS_PER_TYPE = 32;
    static final int MAX_LINES = 128;
    static final int MAX_EPISODE_LINES = 1200;
    private static final int MAX_EPISODE_SLICES = 6;

    private final ZabbixApi zabbix;
    private final GraphCatalogRepository catalogs;
    private final ObjectMapper json;

    public ZabbixGraphDiscovery(ZabbixApi zabbix, GraphCatalogRepository catalogs, ObjectMapper json) {
        this.zabbix = zabbix;
        this.catalogs = catalogs;
        this.json = json;
    }

    Catalog catalog(Instant asOf, boolean historical) {
        if (historical) {
            return catalogs.at(asOf).orElseGet(() -> new Catalog(null, List.of()));
        }
        try {
            List<HostInfo> hosts = zabbix.hosts().stream().map(ZabbixGraphDiscovery::hostInfo)
                    .sorted(Comparator.comparing(HostInfo::host)).toList();
            return catalogs.record(asOf, hosts);
        } catch (ZabbixApiException e) {
            LOG.warn("Каталог для построения карты недоступен: {}", e.getMessage());
            return new Catalog(null, List.of());
        }
    }

    private static HostInfo hostInfo(Host host) {
        List<Tag> tags = host.tags().stream().filter(t -> "depends_on".equals(t.tag()) || "service_alias".equals(t.tag()))
                .map(t -> new Tag(t.tag(), t.value() == null ? "" : t.value()))
                .sorted(Comparator.comparing(Tag::tag).thenComparing(Tag::value)).toList();
        List<String> addresses = host.interfaces().stream().flatMap(i -> Stream.of(i.ip(), i.dns()))
                .filter(Objects::nonNull).filter(a -> !a.isBlank()).distinct().sorted().toList();
        return new HostInfo(host.host(), host.name(), tags,
                host.hostgroups().stream().map(Host.Group::name).sorted().toList(), host.hostid(), addresses);
    }

    Input discover(Catalog catalog, Instant asOf, Collection<String> incidentHosts) {
        return discover(catalog, asOf, incidentHosts, List.of());
    }

    Input discover(Catalog catalog, Instant asOf, Collection<String> incidentHosts, List<Instant> onsets) {
        var reader = new GraphLogReader(json, new Targets(catalog.hosts()));
        var slices = slices(asOf, onsets);
        Set<String> limitations = new LinkedHashSet<>();
        if (catalog.observedAt() == null) {
            limitations.add("На момент разбора нет доступного снимка каталога Zabbix");
        } else if (!catalog.hosts().isEmpty()) {
            Map<String, String> byId = new LinkedHashMap<>();
            catalog.hosts().stream().sorted(Comparator.comparing((HostInfo h) -> !incidentHosts.contains(h.host()))
                            .thenComparing(HostInfo::host))
                    .limit(MAX_HOSTS).forEach(h -> byId.put(h.id(), h.host()));
            if (catalog.hosts().size() > MAX_HOSTS) {
                limitations.add("Первичный поиск ограничен " + MAX_HOSTS + " хостами");
            }
            for (boolean taggedText : List.of(false, true)) {
                try {
                    List<Item> items = zabbix.graphLogItems(byId.keySet(), taggedText, MAX_ITEMS_PER_TYPE + 1);
                    if (items.size() > MAX_ITEMS_PER_TYPE) {
                        limitations.add("Первичный поиск ограничен " + MAX_ITEMS_PER_TYPE + " элементами каждого типа");
                    }
                    items.stream().limit(MAX_ITEMS_PER_TYPE).forEach(item -> {
                        String host = byId.get(item.hostid());
                        if (host != null) {
                            readItem(reader, item, host, asOf, slices, limitations);
                        }
                    });
                } catch (ZabbixApiException e) {
                    limitations.add("Недоступен список лог-элементов типа " + (taggedText ? "текст" : "лог"));
                }
            }
        }
        return new Input(asOf, catalog, reader.calls.stream().distinct().toList(),
                reader.spans.stream().distinct().toList(), List.copyOf(limitations));
    }

    private static List<TimeWindow> slices(Instant asOf, List<Instant> onsets) {
        Instant first = asOf.minus(ServiceGraphProvider.OBSERVATION_TTL);
        // Keep separate slices around each trigger instead of spending the whole budget on recovery traffic.
        return onsets.stream().filter(t -> !t.isAfter(asOf)).sorted().flatMap(t -> {
            Instant anchor = t.truncatedTo(ChronoUnit.SECONDS);
            return Stream.of(anchor.minusSeconds(30), anchor.minusSeconds(10), anchor.plusSeconds(10));
        }).distinct().map(t -> new TimeWindow(t.isBefore(first) ? first : t,
                t.plusSeconds(20).isAfter(asOf) ? asOf : t.plusSeconds(20)))
                .filter(w -> w.from().isBefore(w.to())).limit(MAX_EPISODE_SLICES).toList();
    }

    private void readItem(GraphLogReader reader, Item item, String host, Instant asOf, List<TimeWindow> slices,
                          Set<String> limitations) {
        Instant from = asOf.minus(ServiceGraphProvider.OBSERVATION_TTL);
        var rows = zabbix.latestHistory(item.type(), List.of(item.itemid()), from, asOf, MAX_LINES + 1);
        Set<HistoryRecord> observed = new LinkedHashSet<>(rows.subList(Math.max(0, rows.size() - MAX_LINES), rows.size()));
        if (rows.size() > MAX_LINES) {
            limitations.add("По элементу " + item.itemid() + " взяты последние " + MAX_LINES
                    + (slices.isEmpty() ? " строк" : " строк и срезы около срабатываний"));
            Instant oldest = observed.stream().map(ZabbixGraphDiscovery::time).min(Comparator.naturalOrder()).orElseThrow();
            for (var slice : slices) {
                if (!slice.from().isBefore(oldest)) continue;
                var older = zabbix.latestHistory(item.type(), List.of(item.itemid()), slice.from(),
                        slice.to().minusNanos(1), MAX_EPISODE_LINES + 1);
                if (older.size() > MAX_EPISODE_LINES) {
                    limitations.add("По элементу " + item.itemid() + " усечён срез около срабатывания");
                }
                older.stream().filter(r -> slice.contains(time(r))).limit(MAX_EPISODE_LINES).forEach(observed::add);
            }
        }
        for (var row : observed) {
            Instant at = time(row);
            if (item.itemid().equals(row.itemid()) && !at.isBefore(from) && !at.isAfter(asOf)) {
                reader.read(host, item.itemid(), at, row.value());
            }
        }
    }

    private static Instant time(HistoryRecord r) {
        return Instant.ofEpochSecond(r.clock(), r.ns());
    }
}
