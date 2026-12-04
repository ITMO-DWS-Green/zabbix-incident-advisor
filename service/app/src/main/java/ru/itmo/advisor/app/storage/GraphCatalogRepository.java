package ru.itmo.advisor.app.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;

@Repository
public class GraphCatalogRepository {
    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public GraphCatalogRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Transactional
    public Catalog record(Instant at, List<HostInfo> hosts) {
        String data;
        try {
            data = json.writeValueAsString(hosts);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Не удалось записать каталог хостов", e);
        }
        byte[] key = jdbc.sql("SELECT sha256(convert_to(:data, 'UTF8'))")
                .param("data", data).query(byte[].class).single();
        jdbc.sql("""
                INSERT INTO graph_catalog (fingerprint, hosts) VALUES (:key, CAST(:data AS jsonb))
                ON CONFLICT DO NOTHING""").param("key", key).param("data", data).update();
        Instant version = at.truncatedTo(ChronoUnit.MICROS);
        int inserted = jdbc.sql("""
                INSERT INTO graph_catalog_observation (observed_at, fingerprint) VALUES (:at, :key)
                ON CONFLICT DO NOTHING""").param("at", Timestamp.from(version)).param("key", key).update();
        return inserted == 1 ? new Catalog(version, hosts) : at(version).orElseThrow();
    }

    public Optional<Catalog> at(Instant cutoff) {
        return jdbc.sql("""
                        SELECT observed_at, hosts FROM graph_catalog_observation JOIN graph_catalog USING (fingerprint)
                        WHERE observed_at <= :at ORDER BY observed_at DESC LIMIT 1""")
                .param("at", Timestamp.from(cutoff.truncatedTo(ChronoUnit.MICROS)))
                .query((rs, row) -> {
                    try {
                        return new Catalog(rs.getTimestamp("observed_at").toInstant(),
                                json.readValue(rs.getString("hosts"), new TypeReference<List<HostInfo>>() { }));
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Не удалось прочитать каталог хостов", e);
                    }
                }).optional();
    }
}
