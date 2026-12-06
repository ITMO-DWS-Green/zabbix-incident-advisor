package ru.itmo.advisor.app.storage;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import ru.itmo.advisor.analysis.stream.LogSignatureStore;

@Repository
public class JdbcLogSignatureStore implements LogSignatureStore {
    private final JdbcTemplate jdbc;

    public JdbcLogSignatureStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    @Transactional
    public void record(Map<String, Map<String, Instant>> byHost) {
        var hosts = new ArrayList<Object[]>();
        var signatures = new ArrayList<Object[]>();
        byHost.forEach((host, patterns) -> {
            hosts.add(new Object[]{host});
            patterns.forEach((pattern, at) -> signatures.add(new Object[]{host, pattern, Timestamp.from(at)}));
        });
        jdbc.batchUpdate("INSERT INTO log_stream_host (host) VALUES (?) ON CONFLICT DO NOTHING", hosts);
        jdbc.batchUpdate("""
                INSERT INTO log_signature (host, fingerprint, first_seen) VALUES (?, sha256(convert_to(?, 'UTF8')), ?)
                ON CONFLICT (host, fingerprint) DO UPDATE SET first_seen = EXCLUDED.first_seen
                WHERE EXCLUDED.first_seen < log_signature.first_seen""", signatures);
    }

    @Override
    public Map<String, Long> counts(Instant after, Instant through) {
        return jdbc.query("""
                SELECT h.host, count(s.first_seen) AS total FROM log_stream_host h
                LEFT JOIN log_signature s ON h.host = s.host AND s.first_seen > ? AND s.first_seen <= ?
                GROUP BY h.host ORDER BY h.host""", rs -> {
            Map<String, Long> counts = new LinkedHashMap<>();
            while (rs.next()) counts.put(rs.getString("host"), rs.getLong("total"));
            return counts;
        }, Timestamp.from(after), Timestamp.from(through));
    }
}
