package ru.itmo.advisor.app.storage;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.model.TimeWindow;

/** Инцидент — строка {@code incident} (шапка и разбор) и его проблемы в {@code incident_problem}. */
@Repository
public class JdbcIncidentRepository implements IncidentRepository {

    private static final String COLUMNS = "id, problem_event_id, trigger_name, severity, hosts, tags, started_at, "
            + "resolved_at, status, analysis_status, analysis, analysis_error, revision";

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public JdbcIncidentRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public void lockIngestion() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtext('advisor.incident.ingest'))").query((rs, n) -> 0).single();
    }

    @Override
    public Optional<Instant> pendingRecovery(long eventId) {
        return jdbc.sql("SELECT resolved_at FROM incident_pending_recovery WHERE event_id = :id").param("id", eventId)
                .query((rs, n) -> rs.getTimestamp(1).toInstant()).optional();
    }

    @Override
    public void rememberRecovery(long eventId, Instant at) {
        jdbc.sql("""
                INSERT INTO incident_pending_recovery (event_id, resolved_at) VALUES (:id, :at)
                ON CONFLICT (event_id) DO NOTHING""").param("id", eventId).param("at", Timestamp.from(at)).update();
    }

    @Override
    public void forgetRecovery(long eventId) {
        jdbc.sql("DELETE FROM incident_pending_recovery WHERE event_id = :id").param("id", eventId).update();
    }

    @Override
    public List<Incident> overlapping(TimeWindow window) {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE started_at < :till "
                        + "AND (resolved_at IS NULL OR resolved_at > :since) ORDER BY started_at, id")
                .param("since", Timestamp.from(window.from())).param("till", Timestamp.from(window.to()))
                .query(this::map).list());
    }

    @Override
    public List<Incident> history(TimeWindow window, List<String> scope, UUID except) {
        if (scope.isEmpty()) return List.of();
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " " + """
                 FROM incident WHERE id <> :id AND started_at < :till AND (resolved_at IS NULL OR resolved_at > :since)
                   AND (EXISTS (SELECT 1 FROM jsonb_array_elements(hosts) h WHERE h->>'host' IN (:hosts))
                     OR EXISTS (SELECT 1 FROM jsonb_array_elements_text(analysis->'scope') s WHERE s IN (:hosts)))
                 ORDER BY started_at, id""")
                .param("id", except).param("hosts", scope).param("since", Timestamp.from(window.from()))
                .param("till", Timestamp.from(window.to())).query(this::map).list());
    }

    @Override
    public Optional<Incident> previous(UUID currentId, Problem problem, String host) {
        return adjacent(currentId, problem, host, true);
    }

    @Override
    public Optional<Incident> nextAfterRecovery(UUID currentId, Problem problem, String host) {
        return adjacent(currentId, problem, host, false);
    }

    private Optional<Incident> adjacent(UUID currentId, Problem problem, String host, boolean previous) {
        if (problem.triggerName().isBlank() && problem.signalTag().isEmpty()) return Optional.empty();
        String boundary = previous ? "p.resolved_at <= :at" : "p.started_at >= :at";
        String order = previous ? "p.resolved_at DESC, p.event_id DESC" : "p.started_at, p.event_id";
        return jdbc.sql("""
                SELECT p.incident_id FROM incident_problem p
                WHERE p.incident_id <> :id AND %s AND p.hosts @> CAST(:host AS jsonb)
                  AND coalesce((SELECT (t->>'tag') || '=' || (t->>'value') FROM jsonb_array_elements(p.tags) t
                                WHERE t->>'tag' IN ('itemid', 'metric', 'error_pattern') AND trim(t->>'value') <> ''
                                ORDER BY array_position(ARRAY['itemid','metric','error_pattern'], t->>'tag') LIMIT 1),
                               'trigger=' || p.trigger_name) = :signature
                ORDER BY %s LIMIT 1""".formatted(boundary, order))
                .param("id", currentId).param("at", Timestamp.from(previous ? problem.startedAt() : problem.resolvedAt()))
                .param("host", write(List.of(Map.of("host", host)))).param("signature", problem.signature())
                .query(UUID.class).optional().flatMap(this::find);
    }

    @Override
    public boolean invalidate(UUID id) {
        return jdbc.sql("""
                UPDATE incident SET revision = revision + 1, analysis_status = 'PENDING', analysis_error = NULL,
                                    updated_at = now()
                WHERE id = :id AND analysis_status <> 'PENDING'""").param("id", id).update() == 1;
    }

    @Override
    @Transactional
    public Optional<Incident> createIfAbsent(Incident i) {
        for (Problem p : i.problems()) {
            if (problemExists(p.eventId())) {
                return Optional.empty();
            }
        }
        if (insertHeader(i) != 1) return Optional.empty();
        i.problems().forEach(p -> insertProblem(i.id(), p));
        return Optional.of(i);
    }

    private int insertHeader(Incident i) {
        return jdbc.sql("""
                        INSERT INTO incident (id, problem_event_id, trigger_name, severity, hosts, tags, started_at,
                                              resolved_at, status, analysis_status)
                        VALUES (:id, :eventId, :name, :severity, CAST(:hosts AS jsonb), CAST(:tags AS jsonb),
                                :startedAt, :resolvedAt, :status, :analysisStatus)
                        ON CONFLICT (problem_event_id) DO NOTHING""")
                .param("id", i.id())
                .param("eventId", i.problemEventId())
                .param("name", i.triggerName())
                .param("severity", i.severity())
                .param("hosts", write(i.hosts()))
                .param("tags", write(i.tags()))
                .param("startedAt", Timestamp.from(i.startedAt()))
                .param("resolvedAt", timestamp(i.resolvedAt()))
                .param("status", i.status().name())
                .param("analysisStatus", i.analysisStatus().name())
                .update();
    }

    @Override
    @Transactional
    public Optional<Incident> addProblem(UUID incidentId, Problem problem) {
        Optional<Incident> incident = find(incidentId);
        if (incident.isEmpty() || insertProblem(incidentId, problem) != 1) {
            return Optional.empty();
        }
        Incident updated = incident.get().withProblem(problem).revised();
        updateHeader(updated);
        return Optional.of(updated);
    }

    @Override
    public Optional<Incident> find(UUID id) {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE id = :id").param("id", id)
                .query(this::map).list()).stream().findFirst();
    }

    @Override
    public Optional<Incident> findByEventId(long eventId) {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE id = "
                        + "(SELECT incident_id FROM incident_problem WHERE event_id = :e)")
                .param("e", eventId).query(this::map).list()).stream().findFirst();
    }

    @Override
    public List<Incident> analyzedByEventIds(List<Long> eventIds) {
        if (eventIds.isEmpty()) return List.of();
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE analysis_status = 'DONE' "
                        + "AND analysis IS NOT NULL AND id IN (SELECT incident_id FROM incident_problem "
                        + "WHERE event_id IN (:ids)) ORDER BY started_at DESC, id")
                .param("ids", eventIds).query(this::map).list());
    }

    @Override
    public List<Incident> findRecent(int limit) {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident ORDER BY started_at DESC LIMIT :limit")
                .param("limit", limit).query(this::map).list());
    }

    @Override
    public List<Incident> findOpen() {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE status = 'OPEN' ORDER BY started_at")
                .query(this::map).list());
    }

    @Override
    public List<Incident> findByAnalysisStatus(AnalysisStatus status) {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE analysis_status = :s "
                        + "ORDER BY started_at")
                .param("s", status.name()).query(this::map).list());
    }

    @Override
    public List<Incident> findAll() {
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident ORDER BY started_at")
                .query(this::map).list());
    }

    @Override
    public List<Incident> findByIds(List<UUID> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return withProblems(jdbc.sql("SELECT " + COLUMNS + " FROM incident WHERE id IN (:ids) ORDER BY started_at")
                .param("ids", ids).query(this::map).list());
    }

    @Override
    @Transactional
    public void regroup(Incident original, List<Incident> groups, Problem recovered) {
        jdbc.sql("UPDATE incident_problem SET resolved_at = :at WHERE event_id = :e")
                .param("at", Timestamp.from(recovered.resolvedAt())).param("e", recovered.eventId()).update();
        updateHeader(groups.getFirst().revised());
        for (Incident part : groups.subList(1, groups.size())) {
            if (insertHeader(part) != 1) throw new IllegalStateException("Конфликт при разделении эпизода");
            jdbc.sql("UPDATE incident_problem SET incident_id = :newId WHERE incident_id = :id AND event_id IN (:ids)")
                    .param("newId", part.id()).param("id", original.id()).param("ids", part.problemEventIds()).update();
        }
    }

    @Override
    public boolean queueAnalysis(UUID id) {
        return jdbc.sql("UPDATE incident SET analysis_status = 'PENDING', updated_at = now() "
                        + "WHERE id = :id AND analysis_status IN ('PENDING', 'DONE', 'FAILED')")
                .param("id", id).update() == 1;
    }

    @Override
    public boolean requeueInterruptedAnalysis(UUID id) {
        return jdbc.sql("UPDATE incident SET analysis_status = 'PENDING', updated_at = now() "
                        + "WHERE id = :id AND analysis_status = 'RUNNING'")
                .param("id", id).update() == 1;
    }

    @Override
    @Transactional
    public Optional<Incident> claimAnalysis(UUID id) {
        lockIngestion();
        int changed = jdbc.sql("UPDATE incident SET analysis_status = 'RUNNING' WHERE id = :id "
                        + "AND analysis_status = 'PENDING'").param("id", id).update();
        return changed == 1 ? find(id) : Optional.empty();
    }

    @Override
    @Transactional
    public boolean saveAnalysis(UUID id, AnalysisResult result, String comment) {
        int saved = jdbc.sql("UPDATE incident SET analysis = CAST(:a AS jsonb), analysis_status = 'DONE', analysis_error = NULL, "
                        + "updated_at = now() WHERE id = :id AND revision = :revision AND analysis_status = 'RUNNING'")
                .param("a", write(result)).param("id", id).param("revision", result.episode().revision()).update();
        if (saved == 1 && comment != null) {
            jdbc.sql("""
                    INSERT INTO analysis_comment (incident_id, event_id, body)
                    SELECT incident_id, event_id, :body FROM incident_problem WHERE incident_id = :id
                    """).param("body", comment).param("id", id).update();
        }
        return saved == 1;
    }

    @Override
    public void saveFailure(UUID id, long revision, String error) {
        jdbc.sql("UPDATE incident SET analysis_status = 'FAILED', analysis_error = :e, updated_at = now() "
                        + "WHERE id = :id AND revision = :r AND analysis_status = 'RUNNING'")
                .param("e", error).param("id", id).param("r", revision).update();
    }

    private boolean problemExists(long eventId) {
        return jdbc.sql("SELECT count(*) FROM incident_problem WHERE event_id = :e").param("e", eventId)
                .query(Long.class).single() > 0;
    }

    private int insertProblem(UUID incidentId, Problem p) {
        return jdbc.sql("""
                        INSERT INTO incident_problem (event_id, incident_id, trigger_name, severity, hosts, tags,
                                                      started_at, resolved_at)
                        VALUES (:eventId, :incidentId, :name, :severity, CAST(:hosts AS jsonb), CAST(:tags AS jsonb),
                                :startedAt, :resolvedAt)
                        ON CONFLICT (event_id) DO NOTHING""")
                .param("eventId", p.eventId())
                .param("incidentId", incidentId)
                .param("name", p.triggerName())
                .param("severity", p.severity())
                .param("hosts", write(p.hosts()))
                .param("tags", write(p.tags()))
                .param("startedAt", Timestamp.from(p.startedAt()))
                .param("resolvedAt", timestamp(p.resolvedAt()))
                .update();
    }

    /** Шапка инцидента — сводка по его проблемам (см. {@link Incident#withProblems}). */
    private void updateHeader(Incident i) {
        jdbc.sql("""
                        UPDATE incident SET problem_event_id = :eventId, trigger_name = :name, severity = :severity,
                               hosts = CAST(:hosts AS jsonb), tags = CAST(:tags AS jsonb), started_at = :startedAt,
                               resolved_at = :resolvedAt, status = :status, updated_at = now(),
                               revision = :revision, analysis_status = 'PENDING', analysis_error = NULL
                        WHERE id = :id""")
                .param("id", i.id())
                .param("eventId", i.problemEventId())
                .param("name", i.triggerName())
                .param("severity", i.severity())
                .param("hosts", write(i.hosts()))
                .param("tags", write(i.tags()))
                .param("startedAt", Timestamp.from(i.startedAt()))
                .param("resolvedAt", timestamp(i.resolvedAt()))
                .param("status", i.status().name())
                .param("revision", i.revision())
                .update();
    }

    /** Подгрузить проблемы одним запросом на весь список. */
    private List<Incident> withProblems(List<Incident> incidents) {
        if (incidents.isEmpty()) {
            return incidents;
        }
        Map<UUID, List<Problem>> byIncident = jdbc.sql("SELECT * FROM incident_problem WHERE incident_id IN (:ids)")
                .param("ids", incidents.stream().map(Incident::id).toList())
                .query((rs, n) -> Map.entry(rs.getObject("incident_id", UUID.class), mapProblem(rs)))
                .list().stream()
                .collect(Collectors.groupingBy(Map.Entry::getKey, LinkedHashMap::new,
                        Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
        return incidents.stream().map(i -> new Incident(i.id(), i.problemEventId(), i.triggerName(), i.severity(),
                i.hosts(), i.tags(), i.startedAt(), i.resolvedAt(), i.status(), i.analysisStatus(), i.analysis(),
                i.analysisError(), byIncident.get(i.id()), i.revision())).toList();
    }

    private Problem mapProblem(ResultSet rs) throws SQLException {
        Timestamp resolved = rs.getTimestamp("resolved_at");
        return new Problem(
                rs.getLong("event_id"),
                rs.getString("trigger_name"),
                rs.getInt("severity"),
                read(rs.getString("hosts"), new TypeReference<List<HostRef>>() { }),
                read(rs.getString("tags"), new TypeReference<List<Tag>>() { }),
                rs.getTimestamp("started_at").toInstant(),
                resolved == null ? null : resolved.toInstant());
    }

    private Incident map(ResultSet rs, int row) throws SQLException {
        Timestamp resolved = rs.getTimestamp("resolved_at");
        String analysis = rs.getString("analysis");
        return new Incident(
                rs.getObject("id", UUID.class),
                rs.getLong("problem_event_id"),
                rs.getString("trigger_name"),
                rs.getInt("severity"),
                read(rs.getString("hosts"), new TypeReference<List<HostRef>>() { }),
                read(rs.getString("tags"), new TypeReference<List<Tag>>() { }),
                rs.getTimestamp("started_at").toInstant(),
                resolved == null ? null : resolved.toInstant(),
                IncidentStatus.valueOf(rs.getString("status")),
                AnalysisStatus.valueOf(rs.getString("analysis_status")),
                analysis == null ? null : read(analysis, new TypeReference<AnalysisResult>() { }),
                rs.getString("analysis_error"), null, rs.getLong("revision"));
    }

    private static Timestamp timestamp(Instant t) {
        return t == null ? null : Timestamp.from(t);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String value, TypeReference<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
