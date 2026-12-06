package ru.itmo.advisor.app.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.itmo.advisor.domain.model.Problem;

/** Вызывается под общей блокировкой приёма событий. Решение привязано к event_id и одному вхождению окна. */
@Repository
public class ExpectedEventRepository {
    private final JdbcClient jdbc;
    private final ExpectedWindowRepository windows;
    private final ObjectMapper json;
    private final Clock clock;

    public ExpectedEventRepository(JdbcClient jdbc, ExpectedWindowRepository windows, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.windows = windows;
        this.json = json;
        this.clock = clock;
    }

    public Set<Long> knownAmong(Collection<Long> ids) {
        if (ids.isEmpty()) return Set.of();
        return jdbc.sql("SELECT event_id FROM expected_window_event WHERE event_id = ANY(:ids)")
                .param("ids", ids.toArray(Long[]::new), Types.ARRAY).query(Long.class).set();
    }

    public List<Long> openIds() {
        return jdbc.sql("SELECT event_id FROM expected_window_event WHERE resolved_at IS NULL").query(Long.class).list();
    }

    public boolean hold(Problem p) {
        var occurrence = windows.occurrenceFor(p).orElse(null);
        if (occurrence == null || (!p.isOpen() && p.resolvedAt().isAfter(occurrence.end()))) return false;
        try {
            jdbc.sql("""
                    INSERT INTO expected_window_event (event_id, window_id, started_at, window_end, resolved_at, problem)
                    VALUES (:id, :windowId, :start, :end, :resolved, CAST(:problem AS jsonb))
                    """).param("id", p.eventId()).param("windowId", occurrence.id()).param("start", Timestamp.from(p.startedAt()))
                    .param("end", Timestamp.from(occurrence.end())).param("resolved", p.isOpen() ? null : Timestamp.from(p.resolvedAt()))
                    .param("problem", p.isOpen() ? json.writeValueAsString(p) : null).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось сохранить событие ожидаемого окна", e);
        }
        return true;
    }

    public void recover(long id, Instant at) {
        jdbc.sql("""
                UPDATE expected_window_event SET resolved_at = :at,
                       problem = CASE WHEN :at <= window_end THEN NULL ELSE problem END
                WHERE event_id = :id AND resolved_at IS NULL AND :at >= started_at
                """).param("id", id).param("at", Timestamp.from(at)).update();
    }

    /** Удаление и передача в обычный конвейер проходят в одной транзакции. */
    public List<Problem> releaseDue() {
        return jdbc.sql("""
                DELETE FROM expected_window_event WHERE problem IS NOT NULL
                   AND ((resolved_at IS NULL AND window_end <= :now) OR resolved_at > window_end)
                RETURNING problem, resolved_at
                """).param("now", Timestamp.from(clock.instant())).query((rs, row) -> {
                    try {
                        Problem p = json.readValue(rs.getString("problem"), Problem.class);
                        Timestamp recovery = rs.getTimestamp("resolved_at");
                        return recovery == null ? p : p.recoveredAt(recovery.toInstant());
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Не удалось прочитать событие ожидаемого окна", e);
                    }
                }).list().stream().sorted(Comparator.comparing(Problem::startedAt).thenComparingLong(Problem::eventId)).toList();
    }
}
