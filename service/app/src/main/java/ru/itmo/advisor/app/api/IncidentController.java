package ru.itmo.advisor.app.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.analysis.graph.IncidentImpact;
import ru.itmo.advisor.analysis.explain.PostmortemWriter;
import ru.itmo.advisor.analysis.explain.PostmortemWriter.ProblemHistory;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.incident.AnalysisScheduler;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Feedback;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Tag;

/** API для модуля интерфейса Zabbix: список и карточка инцидента, повторный разбор, оценка инженером. */
@RestController
@RequestMapping("/api/incidents")
public class IncidentController {

    private final IncidentRepository incidents;
    private final FeedbackRepository feedback;
    private final AnalysisScheduler scheduler;
    private final Clock clock;

    public IncidentController(IncidentRepository incidents, FeedbackRepository feedback, AnalysisScheduler scheduler,
                              Clock clock) {
        this.incidents = incidents;
        this.feedback = feedback;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    public record Summary(UUID id, long problemEventId, String triggerName, int severity, List<HostRef> hosts,
                          Instant startedAt, Instant resolvedAt, IncidentStatus status, AnalysisStatus analysisStatus,
                          String topSuspect, String summary, int problemCount) {

        static Summary of(Incident i) {
            AnalysisResult a = i.analysis();
            return new Summary(i.id(), i.problemEventId(), i.triggerName(), i.severity(), i.hosts(), i.startedAt(),
                    i.resolvedAt(), i.status(), i.analysisStatus(), a == null ? null : a.topSuspect(),
                    a == null || a.explanation() == null ? null : a.explanation().summary(), i.problems().size());
        }
    }

    public record Details(UUID id, long problemEventId, String triggerName, int severity, List<HostRef> hosts,
                          List<Tag> tags, Instant startedAt, Instant resolvedAt, IncidentStatus status,
                          AnalysisStatus analysisStatus, String analysisError, AnalysisResult analysis,
                          List<Feedback> feedback, List<Problem> problems, long revision, IncidentImpact impact) {
    }

    public record FeedbackRequest(@NotNull Feedback.Verdict verdict, String actualSource, String comment, Instant analyzedAt) {
    }

    @GetMapping
    public List<Summary> list(@RequestParam(defaultValue = "100") int limit) {
        return incidents.findRecent(Math.min(limit, 1000)).stream().map(Summary::of).toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<Details> get(@PathVariable UUID id) {
        return incidents.find(id)
                .map(i -> new Details(i.id(), i.problemEventId(), i.triggerName(), i.severity(), i.hosts(), i.tags(),
                        i.startedAt(), i.resolvedAt(), i.status(), i.analysisStatus(), i.analysisError(),
                        i.analysis(), feedback.findByIncident(i.id()), i.problems(), i.revision(),
                        IncidentImpact.assess(i)))
                .map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    public record PostmortemRequest(long revision, @NotNull List<@NotNull ProblemHistory> history) { }

    /** Модуль сам получает историю через event.get в текущей сессии Zabbix. */
    @PostMapping("/{id}/postmortem")
    public ResponseEntity<?> postmortem(@PathVariable UUID id, @Valid @RequestBody PostmortemRequest request) {
        var found = incidents.find(id);
        if (found.isEmpty()) return ResponseEntity.notFound().build();
        var incident = found.get();
        if (incident.status() != IncidentStatus.RESOLVED) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Инцидент ещё открыт"));
        }
        var events = request.history().stream().map(ProblemHistory::eventId).toList();
        if (request.revision() != incident.revision() || !events.equals(incident.problemEventIds())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Состав инцидента изменился. Скачайте черновик ещё раз"));
        }
        return ResponseEntity.ok(Map.of("markdown",
                PostmortemWriter.write(incident, feedback.findByIncident(id), request.history())));
    }

    @PostMapping("/{id}/reanalyze")
    public ResponseEntity<?> reanalyze(@PathVariable UUID id) {
        return switch (scheduler.reanalyze(id)) {
            case ACCEPTED -> ResponseEntity.accepted().build();
            case BUSY -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Разбор уже запланирован или выполняется"));
            case NOT_FOUND -> ResponseEntity.notFound().build();
        };
    }

    @PostMapping("/{id}/feedback")
    @Transactional
    public ResponseEntity<?> feedback(@PathVariable UUID id, @Valid @RequestBody FeedbackRequest body,
                                         @RequestHeader(value = SecurityFilter.USER_HEADER, required = false) String user) {
        if (!feedback.lockIncident(id)) return ResponseEntity.notFound().build();
        var incident = incidents.find(id).orElseThrow();
        var analysis = incident.analysis();
        if (analysis == null || incident.analysisStatus() != AnalysisStatus.DONE ||
                (body.analyzedAt() != null && !body.analyzedAt().equals(analysis.analyzedAt()))) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Разбор обновился. Откройте актуальную версию."));
        }
        String source = body.actualSource() == null || body.actualSource().isBlank() ? null : body.actualSource().strip();
        if (source != null && (!analysis.scope().contains(source) || body.verdict() != Feedback.Verdict.WRONG)) {
            return ResponseEntity.badRequest().body(Map.of("error", "При неверной оценке выберите сервис из этого разбора."));
        }
        feedback.save(new Feedback(id, body.verdict(), source, body.comment(), user, clock.instant()), analysis);
        return ResponseEntity.status(HttpStatus.CREATED).build();
    }
}
