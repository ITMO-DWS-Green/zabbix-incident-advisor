package ru.itmo.advisor.app.storage;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class AnalysisCommentRepository {

    private final JdbcClient jdbc;

    public AnalysisCommentRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record Pending(UUID id, long eventId, String body, int attempts) { }

    public List<UUID> due(UUID incidentId, int limit) {
        return jdbc.sql("""
                SELECT id FROM analysis_comment
                WHERE next_attempt_at <= now()
                  AND (CAST(:incident AS uuid) IS NULL OR incident_id = :incident)
                ORDER BY next_attempt_at, id LIMIT :limit
                """).param("incident", incidentId).param("limit", limit).query(UUID.class).list();
    }

    public Optional<Pending> lockDue(UUID id) {
        return jdbc.sql("""
                SELECT id, event_id, body, attempts FROM analysis_comment
                WHERE id = :id AND next_attempt_at <= now()
                FOR UPDATE SKIP LOCKED
                """).param("id", id).query((rs, row) ->
                new Pending(rs.getObject("id", UUID.class), rs.getLong("event_id"),
                        rs.getString("body"), rs.getInt("attempts"))).optional();
    }

    public void delivered(UUID id) {
        jdbc.sql("DELETE FROM analysis_comment WHERE id = :id").param("id", id).update();
    }

    public void retry(UUID id, long delaySeconds) {
        jdbc.sql("""
                UPDATE analysis_comment SET attempts = LEAST(attempts + 1, 16),
                    next_attempt_at = clock_timestamp() + :delay * interval '1 second'
                WHERE id = :id
                """).param("id", id).param("delay", delaySeconds).update();
    }
}
