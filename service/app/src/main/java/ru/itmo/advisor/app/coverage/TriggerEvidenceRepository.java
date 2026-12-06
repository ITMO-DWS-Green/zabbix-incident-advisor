package ru.itmo.advisor.app.coverage;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class TriggerEvidenceRepository {
    public record Evidence(int incidents, BigDecimal minExpected, BigDecimal maxExpected,
                           BigDecimal minActual, BigDecimal maxActual) { }

    private final JdbcClient jdbc;

    public TriggerEvidenceRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Evidence forItem(String host, String itemId, Instant from, Instant to) {
        return jdbc.sql("""
                SELECT count(DISTINCT i.id), min(d.expected), max(d.expected), min(d.actual), max(d.actual)
                  FROM incident i CROSS JOIN LATERAL jsonb_to_recordset(i.analysis->'deviations')
                       AS d(host text, "itemId" text, expected numeric, actual numeric)
                 WHERE i.analysis_status = 'DONE' AND i.resolved_at BETWEEN :since AND :until
                   AND d.host = :host AND d."itemId" = :item AND d.expected IS NOT NULL AND d.actual IS NOT NULL
                """).param("since", Timestamp.from(from)).param("until", Timestamp.from(to))
                .param("host", host).param("item", itemId)
                .query((r, n) -> new Evidence(r.getInt(1), r.getBigDecimal(2), r.getBigDecimal(3),
                        r.getBigDecimal(4), r.getBigDecimal(5))).single();
    }

    public void lockItem(String itemId) {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))")
                .param("key", "advisor.trigger." + itemId).query((r, n) -> 0).single();
    }
}
