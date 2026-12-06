package ru.itmo.advisor.app.storage;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import ru.itmo.advisor.analysis.ranking.ReviewCalibration;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.Feedback;
import ru.itmo.advisor.domain.model.Suspect;

@Repository
public class FeedbackRepository implements ReviewCalibration {
    private final JdbcClient jdbc;

    public FeedbackRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Не даём разбору смениться между проверкой формы и записью признаков. */
    public boolean lockIncident(UUID incidentId) {
        return jdbc.sql("SELECT id FROM incident WHERE id = :id FOR SHARE").param("id", incidentId)
                .query(UUID.class).optional().isPresent();
    }

    public void save(Feedback f, AnalysisResult analysis) {
        Suspect first = analysis.suspects().isEmpty() ? null : analysis.suspects().getFirst();
        String prediction = first != null && (first.hypothesis() == null
                || first.hypothesis().location() == Suspect.Location.SERVICE) ? first.host() : null;
        String actual = f.verdict() == Feedback.Verdict.CORRECT ? prediction : f.actualSource();
        Set<String> confirmed = forHost(analysis, actual);
        Set<String> rejected = f.verdict() == Feedback.Verdict.WRONG && prediction != null
                ? ReviewCalibration.signals(analysis.deviations(), analysis.logEvidence(), prediction) : Set.of();
        if (!rejected.isEmpty()) rejected.removeAll(confirmed);
        jdbc.sql("""
                INSERT INTO feedback (incident_id, verdict, actual_source, comment, author, created_at,
                                      analyzed_at, confirmed_signals, rejected_signals)
                VALUES (:i, :v, :s, :c, :a, :t, :reviewed, :confirmed, :rejected)""")
                .param("i", f.incidentId()).param("v", f.verdict().name()).param("s", f.actualSource())
                .param("c", f.comment()).param("a", f.author()).param("t", Timestamp.from(f.createdAt()))
                .param("reviewed", Timestamp.from(analysis.analyzedAt()))
                .param("confirmed", confirmed.toArray(String[]::new), java.sql.Types.ARRAY)
                .param("rejected", rejected.toArray(String[]::new), java.sql.Types.ARRAY).update();
    }

    private static Set<String> forHost(AnalysisResult analysis, String host) {
        return host == null ? Set.of() : ReviewCalibration.signals(analysis.deviations(), analysis.logEvidence(), host);
    }

    public List<Feedback> findByIncident(UUID incidentId) {
        return jdbc.sql("SELECT * FROM feedback WHERE incident_id = :i ORDER BY created_at, id")
                .param("i", incidentId)
                .query((rs, n) -> new Feedback(rs.getObject("incident_id", UUID.class),
                        Feedback.Verdict.valueOf(rs.getString("verdict")), rs.getString("actual_source"),
                        rs.getString("comment"), rs.getString("author"), rs.getTimestamp("created_at").toInstant()))
                .list();
    }

    public record Week(LocalDate week, long correct, long total) { }

    public List<Week> weekly() {
        return jdbc.sql("""
                WITH reviews AS (
                    SELECT DISTINCT ON (incident_id, analyzed_at) created_at, verdict FROM feedback
                    ORDER BY incident_id, analyzed_at, created_at DESC, id DESC
                )
                SELECT date_trunc('week', created_at AT TIME ZONE 'UTC')::date AS week,
                       count(*) FILTER (WHERE verdict = 'CORRECT') AS correct, count(*) AS total
                FROM reviews GROUP BY week ORDER BY week DESC""")
                .query((rs, n) -> new Week(rs.getObject("week", LocalDate.class),
                        rs.getLong("correct"), rs.getLong("total"))).list();
    }

    @Override
    public Map<String, Votes> votesBefore(UUID incidentId, Instant before, Collection<String> signals) {
        if (signals.isEmpty()) return Map.of();
        // Один инцидент даёт один голос о признаке, даже после повторного разбора или нескольких отправок.
        return jdbc.sql("""
                WITH reviews AS (
                    SELECT DISTINCT ON (incident_id) confirmed_signals, rejected_signals FROM feedback
                    WHERE created_at < :before AND incident_id <> :id AND analyzed_at IS NOT NULL
                    ORDER BY incident_id, created_at DESC, id DESC
                )
                SELECT signal, count(*) FILTER (WHERE signal = ANY(confirmed_signals)) AS confirmed,
                       count(*) FILTER (WHERE signal = ANY(rejected_signals)) AS rejected
                FROM reviews CROSS JOIN LATERAL unnest(confirmed_signals || rejected_signals) signal
                WHERE signal IN (:signals) GROUP BY signal""")
                .param("before", Timestamp.from(before)).param("id", incidentId).param("signals", signals)
                .query(rs -> {
                    Map<String, Votes> votes = new HashMap<>();
                    while (rs.next()) votes.put(rs.getString("signal"), new Votes(rs.getInt("confirmed"), rs.getInt("rejected")));
                    return votes;
                });
    }
}
