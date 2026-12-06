package ru.itmo.advisor.app.shift;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.ToLongFunction;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.ProblemPeriod;

@Service
public class ShiftSummaryService {
    private static final int EXAMPLES = 2;

    public record Section<T>(long total, List<T> examples) { }
    public record Analysis(UUID incidentId, String title, String summary) { }
    public record Report(Instant from, Instant to, Section<String> started, Section<String> resolved,
                         Section<String> open, Section<Analysis> analyses) { }

    private final ZabbixApi zabbix;
    private final JdbcClient jdbc;

    public ShiftSummaryService(ZabbixApi zabbix, JdbcClient jdbc) {
        this.zabbix = zabbix;
        this.jdbc = jdbc;
    }

    public Report read(long from, long to, List<Long> problemIds, List<Long> analysisIds) {
        var problems = zabbix.problemPeriods(problemIds);
        var started = section(problems, p -> p.clock() >= from && p.clock() < to, ProblemPeriod::clock);
        var resolved = section(problems, p -> p.recoveryClock() > 0 && p.recoveryClock() >= from
                && p.recoveryClock() < to, ProblemPeriod::recoveryClock);
        var open = section(problems, p -> p.clock() < to && (p.recoveryClock() == 0 || p.recoveryClock() >= to),
                ProblemPeriod::clock);
        Instant start = Instant.ofEpochSecond(from), end = Instant.ofEpochSecond(to);
        return new Report(start, end, started, resolved, open, analyses(from, to, analysisIds));
    }

    private static Section<String> section(List<ProblemPeriod> problems, Predicate<ProblemPeriod> included,
                                          ToLongFunction<ProblemPeriod> time) {
        var matches = problems.stream().filter(included).toList();
        var priority = Comparator.comparingInt(ProblemPeriod::severity).thenComparingLong(time)
                .thenComparingLong(ProblemPeriod::eventid).reversed();
        var examples = matches.stream().sorted(priority).limit(EXAMPLES)
                .map(p -> shorten(p.name(), 72)).toList();
        return new Section<>(matches.size(), examples);
    }

    // Старые разборы без времени завершения и целые JSON-числа с неизвестной единицей пропускаются.
    private static final String COMPLETED = """
            WITH timed AS (
                SELECT i.*, CASE jsonb_typeof(analysis->'completedAt')
                    WHEN 'string' THEN extract(epoch FROM regexp_replace(analysis->>'completedAt',
                            '([.][0-9]{6})[0-9]+', '\\1')::timestamptz)
                    WHEN 'number' THEN CASE WHEN position('.' IN (analysis->>'completedAt')) > 0
                                           THEN (analysis->>'completedAt')::numeric END
                    END AS completed
                FROM incident i WHERE analysis IS NOT NULL
            )
            """;

    /** В том числе проблемы, закрытые до смены, если дежурный получил их разбор во время смены. */
    public List<Long> analysisEventIds(long from, long to) {
        return jdbc.sql(COMPLETED + """
                SELECT p.event_id FROM timed i JOIN incident_problem p ON p.incident_id = i.id
                WHERE i.completed >= :start AND i.completed < :end
                LIMIT 10001
                """).param("start", from).param("end", to).query(Long.class).list();
    }

    private Section<Analysis> analyses(long from, long to, List<Long> visibleIds) {
        if (visibleIds.isEmpty()) return new Section<>(0, List.of());
        var rows = jdbc.sql(COMPLETED + """
                SELECT i.id, i.trigger_name, coalesce(nullif(i.analysis #>> '{explanation,summary}', ''),
                           i.analysis #>> '{suspects,0,host}', '') AS summary, count(*) OVER () AS total
                FROM timed i
                WHERE i.completed >= :start AND i.completed < :end
                  AND i.id IN (SELECT p.incident_id FROM incident_problem p WHERE p.event_id IN (:ids))
                  AND NOT EXISTS (SELECT 1 FROM incident_problem p
                                  WHERE p.incident_id = i.id AND p.event_id NOT IN (:ids))
                ORDER BY i.severity DESC, i.completed DESC, i.id
                LIMIT :limit
                """).param("ids", visibleIds).param("start", from).param("end", to)
                .param("limit", EXAMPLES).query((rs, n) -> new AnalysisRow(rs.getLong("total"),
                        new Analysis(rs.getObject("id", UUID.class), shorten(rs.getString("trigger_name"), 72),
                                shorten(rs.getString("summary"), 140)))).list();
        return new Section<>(rows.isEmpty() ? 0 : rows.getFirst().total(),
                rows.stream().map(AnalysisRow::analysis).toList());
    }

    private record AnalysisRow(long total, Analysis analysis) { }

    private static String shorten(String text, int limit) {
        String line = text.strip().replaceAll("\\s+", " ");
        return line.codePointCount(0, line.length()) <= limit ? line
                : line.substring(0, line.offsetByCodePoints(0, limit - 1)).stripTrailing() + "…";
    }
}
