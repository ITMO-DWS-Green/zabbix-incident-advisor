package ru.itmo.advisor.analysis.logs;

import java.util.HashSet;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.LogPattern;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.model.LogEvidence.Assessment;
import ru.itmo.advisor.domain.model.LogEvidence.Strength;
import ru.itmo.advisor.domain.port.LogEvidenceExtractor;

/** Groups distinct deliveries, then compares rates on clean exposure from the episode. */
public class PatternLogEvidenceExtractor implements LogEvidenceExtractor {

    public static final int DEFAULT_MAX_PER_HOST = 5;

    private static final int MAX_EXAMPLE = 300;
    private final int maxPerHost;

    public PatternLogEvidenceExtractor() {
        this(DEFAULT_MAX_PER_HOST);
    }

    public PatternLogEvidenceExtractor(int maxPerHost) {
        this.maxPerHost = maxPerHost;
    }

    @Override
    public List<LogEvidence> extract(IncidentContext context) {
        Map<String, List<LogEvidence>> byHost = new LinkedHashMap<>();
        for (LogSeries series : context.logs()) {
            String host = series.item().host();
            var traffic = new LogRateWindow.Traffic(context.metricsOf(host));
            Map<String, List<LogSeries.Line>> patterns = new LinkedHashMap<>();
            var seen = new HashSet<LogSeries.Line>();
            for (var line : series.lines()) {
                if (!context.window().contains(line.time()) || !seen.add(line)) continue;
                String pattern = evidencePattern(line.text());
                if (pattern != null && !pattern.isBlank()) patterns.computeIfAbsent(pattern, k -> new ArrayList<>()).add(line);
            }
            var candidates = byHost.computeIfAbsent(host, k -> new ArrayList<>());
            patterns.forEach((pattern, lines) -> {
                var evidence = assess(context, series, pattern, lines, traffic);
                if (evidence != null) candidates.add(evidence);
            });
        }
        return byHost.values().stream().flatMap(candidates -> candidates.stream().sorted(
                Comparator.comparing((LogEvidence e) -> e.assessment().strength())
                        .thenComparing(e -> LogPattern.parse(e.example()).level(), Comparator.reverseOrder())
                        .thenComparingInt(e -> -e.count()).thenComparing(LogEvidence::firstSeen)
                        .thenComparing(LogEvidence::pattern)).limit(maxPerHost)).toList();
    }

    private static LogEvidence assess(IncidentContext context, LogSeries series, String pattern,
                                      List<LogSeries.Line> lines, LogRateWindow.Traffic traffic) {
        Instant split = context.symptomStart();
        var masks = new ArrayList<>(series.missingHistory());
        if (context.episode() != null) context.episode().contextOnly().stream()
                .filter(m -> m.kind().equals("LOG") && m.host().equals(series.item().host())
                        && m.itemId().equals(series.item().itemId()) && (m.pattern() == null || m.pattern().equals(pattern)))
                .forEach(m -> masks.add(m.interval()));
        masks.sort(Comparator.comparing(TimeWindow::from));
        var after = new TimeWindow(split, context.window().to());
        var cleanAfter = LogRateWindow.clean(after, masks);
        var current = lines.stream().filter(l -> cleanAfter.stream().anyMatch(w -> w.contains(l.time())))
                .sorted(Comparator.comparing(LogSeries.Line::time)).toList();
        if (current.isEmpty()) return null;

        var times = lines.stream().map(LogSeries.Line::time).sorted().toList();
        var before = new TimeWindow(context.window().from(), split);
        var baseline = new LogRateWindow(before, LogRateWindow.clean(before, masks), times, traffic);
        var observed = new LogRateWindow(after, cleanAfter, times, traffic);
        var b = baseline.period;
        var o = observed.period;
        double spread = baseline.spread();
        double mean = b.perMinute() == null ? 0 : b.perMinute();
        double threshold = mean + Math.max(3, Math.max(mean / 2, 2 * spread));
        int run = observed.longestRun(threshold);
        boolean fresh = b.count() == 0 && b.seconds() >= 60;
        var critical = current.stream().filter(l -> LogPattern.parse(l.text()).level() == LogPattern.Level.CRITICAL).findFirst();
        Strength strength;
        String reason;
        if (critical.isPresent() && (fresh || o.count() <= 2 && b.count() <= 2)) {
            strength = Strength.STRONG;
            reason = "Критический уровень записи";
        } else if (b.seconds() < 60) {
            strength = Strength.CONTEXT;
            reason = "Меньше минуты чистой истории для сравнения";
        } else if (fresh) {
            strength = Strength.MODERATE;
            reason = "Шаблон впервые появился на чистом интервале";
        } else if (run >= 2 && o.perMinute() >= threshold) {
            if (b.linesPerRequest() != null && o.linesPerRequest() != null
                    && o.linesPerRequest() <= b.linesPerRequest() * 1.2
                    && (b.serverErrorFraction() == null || o.serverErrorFraction() == null
                        || o.serverErrorFraction() <= b.serverErrorFraction() * 1.2)) {
                strength = Strength.CONTEXT;
                reason = "Рост числа записей объясним ростом нагрузки";
            } else {
                strength = Strength.STRONG;
                reason = "Устойчивый рост частоты сверх обычного разброса";
            }
        } else if (b.count() == 1 && o.count() == 2 && o.perMinute() > mean
                && LogPattern.parse(current.getFirst().text()).level().isError()) {
            strength = Strength.CONTEXT;
            reason = "Слишком мало повторов для вывода о росте";
        } else {
            return null;
        }
        String limitation = b.estimatedRequests() == null || o.estimatedRequests() == null
                ? "Известна только частота во времени: недостаточно данных о запросах"
                : "Объём запросов оценён по RPS. Один запрос может породить несколько строк";
        if (!series.missingHistory().isEmpty()) limitation += ". Исключена усечённая история Zabbix";
        var sample = critical.orElse(current.getFirst());
        String example = sample.text().strip();
        if (example.length() > MAX_EXAMPLE) example = example.substring(0, MAX_EXAMPLE - 1) + "…";
        return new LogEvidence(series.item().host(), series.item().itemId(), pattern, example, o.count(),
                current.getFirst().time(), fresh, new Assessment(b, o, spread, run, strength, reason, limitation));
    }

    /** Пусто для уровней TRACE/DEBUG/INFO, которые не являются признаком сбоя. */
    public static String evidencePattern(String text) {
        LogPattern parsed = LogPattern.parse(text);
        return parsed.level() == LogPattern.Level.NOISE ? null : parsed.pattern();
    }
}
