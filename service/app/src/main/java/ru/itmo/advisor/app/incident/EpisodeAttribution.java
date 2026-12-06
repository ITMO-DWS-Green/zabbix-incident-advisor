package ru.itmo.advisor.app.incident;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.EpisodeAnalysis;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.MonitoredItem;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.MetricDeviationDetector;

/** Отбирает наблюдения до вычисления нормы, шаблонов и первого отклонения. */
final class EpisodeAttribution {
    private record Mask(UUID owner, String host, boolean log, String item, String pattern, TimeWindow interval,
                        String reason, boolean disputedNeighbour) { }
    private record Count(Mask mask, String itemId, String kind) { }

    private final Map<String, List<Mask>> byHost = new HashMap<>();
    private final Map<Count, Integer> counts = new LinkedHashMap<>();

    static List<Instant> boundaries(List<Incident> history) {
        return history.stream().flatMap(i -> i.problems().stream()).flatMap(p -> Stream.of(
                p.startedAt().minus(IncidentContext.MAX_TRIGGER_LEAD), p.startedAt(), p.resolvedAt()))
                .filter(java.util.Objects::nonNull).distinct().sorted().toList();
    }

    static IncidentContext apply(IncidentContext raw, List<Incident> recent, IncidentRepository incidents,
                                 Duration flapWindow, int graphDepth, MetricDeviationDetector detector) {
        var attribution = new EpisodeAttribution();
        Instant historyStart = raw.metrics().stream().flatMap(s -> Stream.concat(
                        s.trends().stream().map(MetricSeries.HourlyTrend::start),
                        s.earlier().stream().map(MetricSeries.Point::time))).min(Comparator.naturalOrder()).orElse(raw.window().from());
        Map<UUID, Incident> history = new LinkedHashMap<>();
        if (historyStart.isBefore(raw.window().from())) {
            incidents.history(new TimeWindow(historyStart, raw.window().from()), raw.scope(), raw.incident().id())
                    .forEach(i -> history.put(i.id(), i));
        }
        recent.forEach(i -> history.put(i.id(), i));
        boolean overlapsSearch = recent.stream().flatMap(i -> i.problems().stream()).anyMatch(p -> !p.isOpen()
                && p.resolvedAt().isAfter(raw.symptomStart()) && !p.resolvedAt().isAfter(raw.incident().startedAt()));
        List<MetricDeviation> candidates = overlapsSearch ? detector.detect(raw) : List.of();
        history.values().forEach(i -> attribution.addMasks(raw, i, graphDepth, candidates));
        var metrics = raw.metrics().stream().map(s -> attribution.metrics(raw.window(), s)).toList();
        var logs = raw.logs().stream().map(s -> attribution.logs(raw.window(), s)).toList();
        List<EpisodeAnalysis.ContextSignal> excluded = new ArrayList<>();
        attribution.counts.forEach((key, count) -> {
            Mask m = key.mask();
            excluded.add(new EpisodeAnalysis.ContextSignal(m.owner(), m.host(), key.itemId(), key.kind(),
                    m.pattern(), m.interval(), m.reason(), count));
        });
        var report = new EpisodeAnalysis(raw.incident().revision(), raw.incident().problemEventIds(), raw.window(),
                new TimeWindow(raw.window().from(), raw.symptomStart()), new TimeWindow(raw.symptomStart(), raw.window().to()),
                relations(raw.incident(), incidents, flapWindow), excluded);
        return new IncidentContext(raw.incident(), raw.window(), raw.graph(), raw.scope(), metrics, logs, report);
    }

    private static List<EpisodeAnalysis.Relation> relations(Incident current, IncidentRepository incidents, Duration flapWindow) {
        List<EpisodeAnalysis.Relation> result = new ArrayList<>();
        for (Problem p : current.problems()) {
            for (String host : p.hostNames().stream().distinct().toList()) {
                incidents.previous(current.id(), p, host).ifPresent(other -> other.problems().stream()
                        .filter(old -> old.sameSignal(p) && old.hostNames().contains(host) && !old.isOpen()
                                && !old.resolvedAt().isAfter(p.startedAt()))
                        .max(Comparator.comparing(Problem::resolvedAt).thenComparingLong(Problem::eventId)).ifPresent(old -> {
                            Duration gap = Duration.between(old.resolvedAt(), p.startedAt());
                            String kind = gap.compareTo(flapWindow) <= 0 ? "POSSIBLE_FLAPPING" : "POSSIBLE_REPEAT";
                            result.add(new EpisodeAnalysis.Relation(other.id(), old.eventId(), p.eventId(), host,
                                    old.resolvedAt(), kind, "На " + host + " повторился " + p.signature()
                                    + " через " + gap.toSeconds() + " с после восстановления события " + old.eventId()));
                        }));
            }
        }
        return result;
    }

    private void addMasks(IncidentContext raw, Incident other, int graphDepth, List<MetricDeviation> candidates) {
        Instant cutoff = raw.window().to();
        for (Problem p : other.problems()) {
            if (!p.startedAt().isBefore(cutoff)) continue;
            Instant end = end(p.resolvedAt(), cutoff);
            boolean beforeCurrent = !end.isAfter(raw.incident().startedAt());
            Instant start = beforeCurrent ? p.startedAt().minus(IncidentContext.MAX_TRIGGER_LEAD) : p.startedAt();
            TimeWindow interval = new TimeWindow(start, end);
            String selector = p.tag("itemid").map(Tag::value).orElse(null);
            String metric = p.tag("metric").map(Tag::value).orElse(null);
            String pattern = p.tag("error_pattern").map(Tag::value).orElse(null);
            boolean numericItem = selector != null && raw.metrics().stream().anyMatch(s -> s.item().itemId().equals(selector));
            for (String host : p.hostNames()) {
                String reason = "Событие " + p.eventId() + " (" + p.triggerName() + ")"
                        + (beforeCurrent ? ", включая пять минут до срабатывания" : "");
                if (pattern == null || metric != null || selector != null) {
                    add(other, host, false, selector != null ? selector : metric, null, interval, reason);
                }
                add(other, host, true, numericItem ? null : selector, pattern, interval, reason + (pattern == null
                        ? ", принадлежность строк этого хоста спорна" : ", совпал шаблон ошибки"));
            }
            // Следы прошлого каскада могут быть на общем соседе без собственного триггера.
            // Граница касается только поиска ранних симптомов. Базовые ряды соседей остаются доступны.
            if (beforeCurrent && end.isAfter(raw.symptomStart())) {
                for (String host : raw.scope()) {
                    if (other.hostNames().contains(host) || p.hostNames().stream().noneMatch(h ->
                            raw.graph().neighbourhood(h, graphDepth).contains(host))) continue;
                    TimeWindow disputed = new TimeWindow(later(start, raw.symptomStart()), end);
                    String reason = "Сосед хоста события " + p.eventId() + " до восстановления, принадлежность спорна";
                    candidates.stream().filter(d -> host.equals(d.host()) && d.startedAt().isBefore(end))
                            .forEach(d -> add(other, host, false, d.itemId(), null,
                                    new TimeWindow(later(disputed.from(), d.startedAt()), end), reason + ", отклонение метрики"));
                    byHost.computeIfAbsent(host, ignored -> new ArrayList<>())
                            .add(new Mask(other.id(), host, true, null, null, disputed, reason + ", запись лога", true));
                }
            }
        }
        var saved = other.analysis();
        if (saved == null) return;
        Instant knownThrough = saved.episode() == null ? saved.analyzedAt() : saved.episode().loadWindow().to();
        if (knownThrough == null || knownThrough.isAfter(cutoff)) return;
        saved.deviations().forEach(d -> add(other, d.host(), false, d.itemId(), null,
                evidenceInterval(other, d.host(), d.startedAt(), cutoff), "Отклонение в разборе эпизода"));
        saved.logEvidence().stream().filter(l -> l.supportsRanking()).forEach(l -> add(other, l.host(), true, l.itemId(), l.pattern(),
                evidenceInterval(other, l.host(), l.firstSeen(), cutoff), "Шаблон ошибки в разборе эпизода"));
    }

    private static TimeWindow evidenceInterval(Incident i, String host, Instant start, Instant cutoff) {
        Instant hostEnd = i.problems().stream().filter(p -> p.hostNames().contains(host))
                .map(p -> end(p.resolvedAt(), cutoff)).max(Comparator.naturalOrder()).orElse(end(i.resolvedAt(), cutoff));
        return new TimeWindow(start, hostEnd);
    }

    private void add(Incident other, String host, boolean log, String item, String pattern, TimeWindow w, String reason) {
        if (w.from() == null || !w.from().isBefore(w.to())) return;
        byHost.computeIfAbsent(host, ignored -> new ArrayList<>())
                .add(new Mask(other.id(), host, log, item, pattern, w, reason, false));
    }

    private List<Mask> matching(MonitoredItem item, boolean log) {
        return byHost.getOrDefault(item.host(), List.of()).stream().filter(m -> m.log() == log
                && (m.item() == null || m.item().equals(item.itemId()) || m.item().equals(item.key()))).toList();
    }

    private MetricSeries metrics(TimeWindow window, MetricSeries series) {
        var item = series.item();
        List<Mask> masks = matching(item, false);
        var points = series.points().stream().filter(p -> window.contains(p.time())
                && !excluded(masks, item, "METRIC", p.time(), null, null)).toList();
        var trends = series.trends().stream().filter(t -> !t.start().plusSeconds(3600).isAfter(window.to())
                && !excluded(masks, item, "TREND", t.start(), t.start().plusSeconds(3600), null)).toList();
        var earlier = series.earlier().stream().filter(p -> p.time().isBefore(window.from())
                && !excluded(masks, item, "METRIC", p.time(), null, null)).toList();
        // Keep ownership boundaries even in a telemetry gap: an old run cannot bridge a recovery.
        masks.forEach(m -> counts.putIfAbsent(new Count(m, item.itemId(), "METRIC"), 0));
        return new MetricSeries(item, points, trends, earlier, series.missingHistory(), series.trendsUnavailable());
    }

    private LogSeries logs(TimeWindow window, LogSeries series) {
        var item = series.item();
        List<Mask> masks = matching(item, true).stream().filter(m -> m.interval().from().isBefore(window.to())
                && window.from().isBefore(m.interval().to())).toList();
        for (Mask m : masks) counts.putIfAbsent(new Count(m, item.itemId(), "LOG"), 0);
        boolean patterns = masks.stream().anyMatch(m -> m.pattern() != null || m.disputedNeighbour());
        var lines = series.lines().stream().filter(l -> window.contains(l.time()) && !excluded(masks, item, "LOG",
                l.time(), null, patterns ? PatternLogEvidenceExtractor.evidencePattern(l.text()) : null)).toList();
        return new LogSeries(item, lines, series.missingHistory());
    }

    private boolean excluded(List<Mask> masks, MonitoredItem item, String kind, Instant time, Instant until, String pattern) {
        boolean excluded = false;
        for (Mask m : masks) {
            boolean inside = until == null ? m.interval().contains(time)
                    : time.isBefore(m.interval().to()) && m.interval().from().isBefore(until);
            if (inside && (!m.disputedNeighbour() || pattern != null) && (m.pattern() == null || m.pattern().equals(pattern))) {
                counts.merge(new Count(m, item.itemId(), kind), 1, Integer::sum);
                excluded = true;
            }
        }
        return excluded;
    }

    private static Instant end(Instant resolvedAt, Instant cutoff) {
        return resolvedAt == null ? cutoff : earlier(resolvedAt, cutoff);
    }

    private static Instant earlier(Instant a, Instant b) { return a.isBefore(b) ? a : b; }
    private static Instant later(Instant a, Instant b) { return a.isAfter(b) ? a : b; }
}
