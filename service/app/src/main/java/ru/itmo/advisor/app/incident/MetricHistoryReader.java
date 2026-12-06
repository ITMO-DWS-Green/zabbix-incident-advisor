package ru.itmo.advisor.app.incident;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.ValueType;

/** history.get limits the entire item group and orders by whole seconds, even for nanosecond samples. */
final class MetricHistoryReader {
    private final ZabbixApi api;
    private final ValueType type;
    private final int limit;
    private final Map<String, Samples> byItem = new LinkedHashMap<>();

    MetricHistoryReader(ZabbixApi api, ValueType type, int limit) {
        this.api = api;
        this.type = type;
        this.limit = Math.clamp(limit, 1, 1024);
    }

    Map<String, Samples> read(List<String> ids, TimeWindow window, Instant trigger, Instant symptomStart,
                              List<Instant> episodeBoundaries) {
        ids.forEach(id -> byItem.put(id, new Samples()));
        var reference = MetricSeries.referenceBefore(trigger);
        var cuts = new TreeSet<>(List.of(reference.from(), reference.to(), window.from(), symptomStart, trigger));
        Duration lookback = Duration.between(window.from(), trigger);
        Instant headEnd = trigger.plus(lookback);
        if (headEnd.isBefore(window.to())) {
            cuts.add(headEnd);
            Instant tail = window.to().minus(lookback);
            if (tail.isAfter(headEnd)) cuts.add(tail);
        }
        cuts.removeIf(t -> t.isAfter(window.to()));
        cuts.add(window.to());
        Instant from = cuts.first();
        for (Instant to : cuts.tailSet(from, false)) {
            var slice = new TimeWindow(from, to);
            var first = fetch(ids, slice, false);
            var boundaries = episodeBoundaries.stream().filter(t -> t.isAfter(slice.from()) && t.isBefore(slice.to()))
                    .distinct().sorted().toList();
            if (first.size() >= limit && !boundaries.isEmpty()) {
                // Refetch the saturated group across known recoveries before a preceding burst consumes the next episode.
                Instant start = slice.from();
                for (Instant end : boundaries) {
                    var part = new TimeWindow(start, end);
                    collect(ids, part, fetch(ids, part, false));
                    start = end;
                }
                var remainder = new TimeWindow(start, slice.to());
                collect(ids, remainder, fetch(ids, remainder, false));
            } else {
                collect(ids, slice, first);
            }
            from = to;
        }
        return byItem;
    }

    private void collect(List<String> ids, TimeWindow slice, List<HistoryRecord> first) {
        if (first.size() < limit) keep(slice, first);
        else if (ids.size() == 1) completeEdges(ids, slice, first, true);
        else {
            // A noisy item can consume every row in the grouped response.
            for (String id : ids) readItem(List.of(id), slice, true);
        }
    }

    private void readItem(List<String> id, TimeWindow slice, boolean refine) {
        var first = fetch(id, slice, false);
        if (first.size() < limit) keep(slice, first);
        else completeEdges(id, slice, first, refine);
    }

    private void completeEdges(List<String> id, TimeWindow slice, List<HistoryRecord> first, boolean refine) {
        var last = fetch(id, slice, true);
        keep(slice, first);
        keep(slice, last);
        if (last.size() < limit) return;
        long left = first.stream().mapToLong(HistoryRecord::clock).max().orElseThrow();
        long right = last.stream().mapToLong(HistoryRecord::clock).min().orElseThrow();
        if (left > right) return; // the pages overlap by at least one full second
        Instant from = slice.from().isAfter(Instant.ofEpochSecond(left)) ? slice.from() : Instant.ofEpochSecond(left);
        Instant until = Instant.ofEpochSecond(right + 1);
        Instant to = slice.to().isBefore(until) ? slice.to() : until;
        if (!from.isBefore(to)) return;
        if (refine && left < right) {
            Instant mid = Instant.ofEpochSecond(left + (right - left + 1) / 2);
            readItem(id, new TimeWindow(from, mid), false);
            readItem(id, new TimeWindow(mid, to), false);
        } else {
            // Neither cursor can prove which nanoseconds in the boundary second were returned.
            byItem.get(id.getFirst()).missing.add(new TimeWindow(from, to));
        }
    }

    private List<HistoryRecord> fetch(List<String> ids, TimeWindow slice, boolean latest) {
        Instant till = slice.to().minusNanos(1);
        return latest ? api.latestHistory(type, ids, slice.from(), till, limit)
                : api.history(type, ids, slice.from(), till, limit);
    }

    private void keep(TimeWindow slice, Collection<HistoryRecord> rows) {
        for (var row : rows) {
            var samples = byItem.get(row.itemid());
            Instant at = Instant.ofEpochSecond(row.clock(), row.ns());
            if (samples != null && slice.contains(at)) {
                samples.values.merge(at, row.asDouble(), (a, b) -> a.equals(b) ? a : Double.NaN);
            }
        }
    }

    static final class Samples {
        private final Map<Instant, Double> values = new TreeMap<>();
        final List<TimeWindow> missing = new ArrayList<>();

        List<MetricSeries.Point> points(TimeWindow window) {
            return values.entrySet().stream().filter(e -> window.contains(e.getKey())
                            && missing.stream().noneMatch(w -> w.contains(e.getKey())))
                    .map(e -> new MetricSeries.Point(e.getKey(), e.getValue())).toList();
        }
    }
}
