package ru.itmo.advisor.app.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Trend;
import ru.itmo.advisor.zabbix.model.ValueType;

/** The same second-inclusive bounds, limits and result ordering as ZabbixApi. */
final class RecordedZabbixApi extends ZabbixApi {
    private static final Comparator<HistoryRecord> ORDER = Comparator.comparingLong(HistoryRecord::clock)
            .thenComparingInt(HistoryRecord::ns).thenComparing(HistoryRecord::itemid);
    private final List<Host> hosts;
    private final List<Item> items;
    private final List<Trend> trends;
    private final Map<String, List<HistoryRecord>> byItem = new HashMap<>();

    RecordedZabbixApi(List<Host> hosts, List<Item> items, List<Trend> trends, Path history) throws Exception {
        super(null);
        this.hosts = hosts;
        this.items = items;
        this.trends = trends;
        var json = new ObjectMapper().readerFor(HistoryRecord.class);
        try (var reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(history)),
                StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null;) {
                HistoryRecord r = json.readValue(line);
                byItem.computeIfAbsent(r.itemid(), id -> new ArrayList<>()).add(r);
            }
        }
        byItem.values().forEach(l -> l.sort(ORDER));
    }

    @Override public List<Host> hosts() { return hosts; }
    @Override public List<Host> hostsByName(Collection<String> names) {
        return hosts.stream().filter(h -> names.contains(h.host())).toList();
    }
    @Override public List<Item> items(Collection<String> ids) {
        return items.stream().filter(i -> ids.contains(i.hostid())).toList();
    }
    @Override public List<Item> graphLogItems(Collection<String> ids, boolean taggedText, int limit) {
        return items(ids).stream().filter(i -> i.logSource() && (i.type() != ValueType.LOG) == taggedText)
                .limit(limit).toList();
    }
    @Override public List<Trend> trends(Collection<String> ids, Instant from, Instant to) {
        return trends.stream().filter(t -> ids.contains(t.itemid()) && t.clock() >= from.getEpochSecond()
                && t.clock() <= to.getEpochSecond()).toList();
    }
    @Override public List<HistoryRecord> history(ValueType type, Collection<String> ids, Instant from, Instant to, int limit) {
        return read(ids, from, to, limit, false);
    }
    @Override public List<HistoryRecord> latestHistory(ValueType type, Collection<String> ids, Instant from, Instant to, int limit) {
        return read(ids, from, to, limit, true);
    }

    private List<HistoryRecord> read(Collection<String> ids, Instant from, Instant to, int limit, boolean latest) {
        var slices = new ArrayList<List<HistoryRecord>>();
        for (String id : ids) {
            var rows = byItem.getOrDefault(id, List.of());
            int lo = lower(rows, from.getEpochSecond());
            int hi = lower(rows, to.getEpochSecond() + 1);
            if (lo < hi) slices.add(rows.subList(latest ? Math.max(lo, hi - limit) : lo,
                    latest ? hi : Math.min(lo + limit, hi)));
        }
        if (slices.size() == 1) return slices.getFirst();
        var sorted = slices.stream().flatMap(List::stream).sorted(ORDER).toList();
        return sorted.subList(latest ? Math.max(0, sorted.size() - limit) : 0,
                latest ? sorted.size() : Math.min(limit, sorted.size()));
    }

    private static int lower(List<HistoryRecord> rows, long second) {
        int lo = 0, hi = rows.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (rows.get(mid).clock() < second) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }
}
