package ru.itmo.advisor.app.storage;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import ru.itmo.advisor.app.incident.ExpectedWindow;
import ru.itmo.advisor.domain.model.Problem;

@Repository
public class ExpectedWindowRepository {
    public record Suggestion(UUID id, ExpectedWindow window, int occurrences, LocalDate lastOccurrence) { }
    public record Confirmed(UUID id, ExpectedWindow window, Instant confirmedAt, long suppressed) { }
    record Occurrence(UUID id, Instant end) { }

    private final JdbcClient jdbc;
    private final Clock clock;
    private final IncidentRepository incidents;

    public ExpectedWindowRepository(JdbcClient jdbc, Clock clock, IncidentRepository incidents) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.incidents = incidents;
    }

    public List<Suggestion> suggestions() {
        Instant now = clock.instant();
        return jdbc.sql("""
                WITH runs AS (
                    SELECT hosts->0->>'host' AS host, trigger_name, severity,
                           started_at AT TIME ZONE 'UTC' AS started, resolved_at AT TIME ZONE 'UTC' AS ended,
                           date_bin('15 minutes', started_at + interval '7 minutes 30 seconds',
                                    timestamptz '2000-01-01 00:00Z') AT TIME ZONE 'UTC' AS anchor
                    FROM incident_problem
                    WHERE started_at >= :since AND resolved_at <= :now AND resolved_at > started_at
                      AND resolved_at - started_at <= interval '2 hours'
                      AND jsonb_array_length(hosts) = 1 AND trim(hosts->0->>'host') <> '' AND trim(trigger_name) <> ''
                ), days AS (
                    SELECT host, trigger_name, severity, anchor::time AS slot, anchor::date AS day,
                           floor(extract(epoch FROM min(started - date_trunc('day', anchor))) / 60)::int - 1 AS lo,
                           ceil(extract(epoch FROM max(ended - date_trunc('day', anchor))) / 60)::int + 1 AS hi
                    FROM runs GROUP BY host, trigger_name, severity, anchor
                ), sequences AS (
                    SELECT days.*, weekday, step,
                           day - step * (row_number() OVER (
                               PARTITION BY host, trigger_name, severity, slot, weekday ORDER BY day))::int AS streak
                    FROM days CROSS JOIN LATERAL (VALUES (0, 1), (extract(isodow FROM day)::int, 7)) p(weekday, step)
                ), recurring AS (
                    SELECT host, trigger_name, severity, slot, weekday, min(lo) AS lo, max(hi) AS hi,
                           count(*) AS occurrences, max(day) AS last_day
                    FROM sequences GROUP BY host, trigger_name, severity, slot, weekday, step, streak
                    HAVING count(*) >= 3 AND max(day) >= (CAST(:now AS timestamptz) AT TIME ZONE 'UTC')::date - step * 2
                )
                SELECT * FROM recurring r WHERE weekday = 0 OR NOT EXISTS (
                    SELECT 1 FROM recurring d WHERE d.weekday = 0 AND
                    (d.host,d.trigger_name,d.severity,d.slot) = (r.host,r.trigger_name,r.severity,r.slot))
                ORDER BY host, trigger_name, severity, slot, weekday
                """).param("since", Timestamp.from(now.minus(Duration.ofDays(35)))).param("now", Timestamp.from(now))
                .query((rs, row) -> {
                    int lo = rs.getInt("lo");
                    int day = rs.getInt("weekday");
                    DayOfWeek weekday = day == 0 ? null : DayOfWeek.of(day).plus(Math.floorDiv(lo, 1440));
                    var window = new ExpectedWindow(rs.getString("host"), rs.getString("trigger_name"),
                            rs.getInt("severity"), weekday, LocalTime.ofSecondOfDay(Math.floorMod(lo, 1440) * 60L),
                            rs.getInt("hi") - lo);
                    return new Suggestion(window.id(), window, rs.getInt("occurrences"),
                            rs.getObject("last_day", LocalDate.class).plusDays(Math.floorDiv(lo, 1440)));
                }).list();
    }

    public List<Confirmed> confirmed() {
        return jdbc.sql("""
                SELECT w.*, (SELECT count(*) FROM expected_window_event e
                             WHERE e.window_id = w.id AND e.problem IS NULL AND e.started_at >= w.confirmed_at) AS suppressed
                FROM expected_window w ORDER BY host, trigger_name, severity, weekday, start_utc""")
                .query((rs, n) -> new Confirmed(rs.getObject("id", UUID.class), window(rs),
                        rs.getTimestamp("confirmed_at").toInstant(), rs.getLong("suppressed"))).list();
    }

    /** Повтор подтверждения того же окна безопасен. Произвольные и устаревшие параметры не принимаются. */
    @Transactional
    public boolean confirm(UUID id) {
        incidents.lockIngestion();
        if (jdbc.sql("SELECT EXISTS (SELECT 1 FROM expected_window WHERE id = :id)")
                .param("id", id).query(Boolean.class).single()) return true;
        var candidate = suggestions().stream().filter(s -> s.id().equals(id)).findFirst();
        if (candidate.isEmpty()) return false;
        ExpectedWindow w = candidate.get().window();
        jdbc.sql("""
                INSERT INTO expected_window (id, host, trigger_name, severity, weekday, start_utc, duration_minutes, confirmed_at)
                VALUES (:id, :host, :trigger, :severity, :day, :start, :duration, :at)
                """).param("id", id).param("host", w.host()).param("trigger", w.triggerName())
                .param("severity", w.severity()).param("day", w.weekday() == null ? 0 : w.weekday().getValue())
                .param("start", w.startUtc()).param("duration", w.durationMinutes())
                .param("at", Timestamp.from(clock.instant())).update();
        return true;
    }

    @Transactional
    public void revoke(UUID id) {
        incidents.lockIngestion();
        jdbc.sql("DELETE FROM expected_window WHERE id = :id").param("id", id).update();
    }

    Optional<Occurrence> occurrenceFor(Problem problem) {
        if (problem.hosts().size() != 1) return Optional.empty();
        return jdbc.sql("""
                SELECT * FROM expected_window WHERE host = :host AND trigger_name = :trigger
                  AND severity = :severity AND confirmed_at <= :at
                """).param("host", problem.hosts().getFirst().host()).param("trigger", problem.triggerName())
                .param("severity", problem.severity()).param("at", Timestamp.from(problem.startedAt()))
                .query((rs, row) -> window(rs)).list().stream()
                .flatMap(w -> w.endContaining(problem.startedAt()).map(end -> new Occurrence(w.id(), end)).stream())
                .min(Comparator.comparing(Occurrence::end).thenComparing(Occurrence::id));
    }

    private static ExpectedWindow window(ResultSet rs) throws SQLException {
        int day = rs.getInt("weekday");
        return new ExpectedWindow(rs.getString("host"), rs.getString("trigger_name"), rs.getInt("severity"),
                day == 0 ? null : DayOfWeek.of(day), rs.getObject("start_utc", LocalTime.class), rs.getInt("duration_minutes"));
    }
}
