package ru.itmo.advisor.app.storage;

import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.itmo.advisor.domain.port.SimilarIncidentFinder;

@Repository
public class JdbcSimilarIncidentFinder implements SimilarIncidentFinder {
    private final JdbcClient jdbc;

    public JdbcSimilarIncidentFinder(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<Match> findPrevious(UUID incidentId, int limit) {
        // Коэффициент Жаккара: общие признаки / объединение. Одного имени источника недостаточно.
        return jdbc.sql("""
                WITH target AS MATERIALIZED (
                    SELECT started_at, advisor_incident_signature(analysis) AS signals
                    FROM incident WHERE id = :id AND analysis_status = 'DONE'
                ), candidates AS MATERIALIZED (
                    SELECT i.id, i.started_at, advisor_incident_signature(i.analysis) AS signals
                    FROM incident i, target t
                    WHERE i.id <> :id AND i.analysis_status = 'DONE' AND i.resolved_at IS NOT NULL
                      AND i.started_at < t.started_at AND i.resolved_at <= t.started_at
                      AND advisor_incident_signature(i.analysis) && t.signals
                ), matches AS (
                    SELECT c.id, c.started_at, s.*,
                           s.hits::double precision / (cardinality(c.signals) + cardinality(t.signals) - s.hits) AS similarity
                    FROM candidates c CROSS JOIN target t CROSS JOIN LATERAL (
                        SELECT count(*) AS hits, bool_or(left(signal, 1) = 'S') AS same_source,
                               count(*) FILTER (WHERE left(signal, 1) = 'M') AS metrics,
                               count(*) FILTER (WHERE left(signal, 1) = 'L') AS logs
                        FROM unnest(c.signals) signal WHERE signal = ANY(t.signals)
                    ) s
                )
                SELECT id, same_source, metrics, logs FROM matches
                WHERE metrics + logs > 0 AND similarity >= 1.0 / 3
                ORDER BY similarity DESC, started_at DESC, id LIMIT :limit""")
                .param("id", incidentId).param("limit", limit)
                .query((rs, n) -> new Match(rs.getObject("id", UUID.class), rs.getBoolean("same_source"),
                        rs.getInt("metrics"), rs.getInt("logs"))).list();
    }
}
