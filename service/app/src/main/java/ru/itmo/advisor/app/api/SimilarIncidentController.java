package ru.itmo.advisor.app.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.Feedback;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.port.SimilarIncidentFinder;
import ru.itmo.advisor.domain.port.SimilarIncidentFinder.Match;

@RestController
public class SimilarIncidentController {
    private final IncidentRepository incidents;
    private final SimilarIncidentFinder finder;
    private final FeedbackRepository feedback;

    public SimilarIncidentController(IncidentRepository incidents, SimilarIncidentFinder finder, FeedbackRepository feedback) {
        this.incidents = incidents;
        this.finder = finder;
        this.feedback = feedback;
    }

    public record Previous(UUID id, String triggerName, Instant startedAt, Instant resolvedAt, String summary,
                           boolean sameSource, int commonMetrics, int commonLogPatterns,
                           List<String> eventIds, List<Feedback> feedback) { }

    @GetMapping("/api/incidents/{id}/similar")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<List<Previous>> similar(@PathVariable UUID id) {
        if (incidents.find(id).isEmpty()) return ResponseEntity.notFound().build();
        var matches = finder.findPrevious(id, 3);
        var previous = incidents.findByIds(matches.stream().map(Match::incidentId).toList()).stream()
                .collect(Collectors.toMap(Incident::id, Function.identity()));
        return ResponseEntity.ok(matches.stream().map(match -> {
            Incident i = previous.get(match.incidentId());
            var explanation = i.analysis().explanation();
            return new Previous(i.id(), i.triggerName(), i.startedAt(), i.resolvedAt(),
                    explanation == null ? null : explanation.summary(), match.sameSource(),
                    match.commonMetrics(), match.commonLogPatterns(),
                    i.problemEventIds().stream().map(String::valueOf).toList(), feedback.findByIncident(i.id()));
        }).toList());
    }
}
