package ru.itmo.advisor.app.incident;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.CauseSymptomPolicy;
import ru.itmo.advisor.domain.port.ExplanationWriter;
import ru.itmo.advisor.domain.port.LogEvidenceExtractor;
import ru.itmo.advisor.domain.port.MetricDeviationDetector;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.SuspectRanker;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;

/**
 * Конвейер разбора — только порядок шагов, без логики:
 * граф → данные → отклонения метрик → логи → подозреваемые → объяснение → сохранить →
 * причина и симптомы → комментарии в Zabbix.
 *
 * <p>Разбор один на инцидент: в него попадают хосты всех проблем инцидента.
 */
@Service
public class AnalysisService {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisService.class);
    /** Increment when the diagnosis pipeline changes. */
    public static final String ALGORITHM_VERSION = "advisor-diagnosis-v2";
    public static final String COMMENT_PREFIX = "[incident-advisor] ";

    private final IncidentRepository incidents;
    private final ContextSource source;
    private final ServiceGraphProvider graphs;
    private final MetricDeviationDetector detector;
    private final LogEvidenceExtractor logExtractor;
    private final SuspectRanker ranker;
    private final ExplanationWriter writer;
    private final CauseSymptomPolicy causes;
    private final ZabbixWriter zabbix;
    private final AnalysisCommentDelivery comments;
    private final AdvisorProperties props;
    private final Clock clock;
    private final AdvisorMetrics metrics;

    public AnalysisService(IncidentRepository incidents, ContextSource source, ServiceGraphProvider graphs,
                           MetricDeviationDetector detector, LogEvidenceExtractor logExtractor, SuspectRanker ranker,
                           ExplanationWriter writer, CauseSymptomPolicy causes, ZabbixWriter zabbix,
                           AdvisorProperties props, Clock clock, AnalysisCommentDelivery comments, AdvisorMetrics metrics) {
        this.incidents = incidents;
        this.source = source;
        this.graphs = graphs;
        this.detector = detector;
        this.logExtractor = logExtractor;
        this.ranker = ranker;
        this.writer = writer;
        this.causes = causes;
        this.zabbix = zabbix;
        this.props = props;
        this.clock = clock;
        this.comments = comments;
        this.metrics = metrics;
    }

    public void analyze(UUID incidentId) {
        Incident incident = incidents.claimAnalysis(incidentId).orElse(null);
        if (incident == null) {
            return;
        }
        long started = System.nanoTime();
        try {
            Instant now = clock.instant();
            boolean historical = incident.resolvedAt() != null && !incident.resolvedAt().isAfter(now);
            Instant asOf = historical ? incident.resolvedAt() : now;
            var catalog = source.catalog(asOf, historical);
            ServiceGraph graph = graphs.build(source.discover(catalog, asOf, incident));
            var scope = incident.hostNames().stream().flatMap(h -> graph.neighbourhood(h, props.analysis().graphDepth()).stream())
                    .distinct().toList();
            var window = new TimeWindow(incident.startedAt().minus(props.analysis().lookback()), asOf);
            var history = incidents.history(window, scope, incidentId);
            IncidentContext raw = source.load(incident, graph, asOf, EpisodeAttribution.boundaries(history));
            IncidentContext scoped = EpisodeAttribution.apply(raw, history, incidents, props.incident().mergeWindow(),
                    props.analysis().graphDepth(), detector);
            var evaluated = detector.assess(scoped);
            List<MetricDeviation> deviations = evaluated.deviations();
            var context = new IncidentContext(scoped.incident(), scoped.window(), scoped.graph(), scoped.scope(),
                    scoped.metrics(), scoped.logs(), scoped.episode().withMetricAssessments(evaluated.assessments()));
            List<LogEvidence> logs = logExtractor.extract(context);
            var calls = DependencyEvidence.observe(context, catalog, logs);
            List<Suspect> suspects = DependencyEvidence.localize(context, deviations, logs, calls,
                    ranker.rank(context, deviations, logs, calls));
            Explanation explanation = writer.write(context, suspects, deviations, logs);
            // Время готовности разбора, а не его последующей публикации в Zabbix.
            var graphSnapshot = graphs.withMetricCandidates(graph, deviations);
            Instant completedAt = clock.instant();
            AnalysisResult previous = incident.analysis();
            Instant firstCompletedAt = previous == null ? completedAt : previous.firstCompletedAt();
            var result = new AnalysisResult(completedAt, context.scope(), suspects, deviations, logs, explanation,
                    completedAt, graphSnapshot, context.episode(), calls, Diagnosis.from(suspects), firstCompletedAt, ALGORITHM_VERSION);
            String comment = props.zabbix().comment() && explanation != null ? analysisComment(incident, result) : null;
            if (!incidents.saveAnalysis(incidentId, result, comment)) return;
            metrics.completed(System.nanoTime() - started);
            LOG.info("Разобран инцидент {} ({}, проблем: {}): источник {}", incidentId, incident.triggerName(),
                    incident.problems().size(), result.topSuspect());
        } catch (RuntimeException e) {
            metrics.failed();
            LOG.warn("Разбор инцидента {} не удался: {}", incidentId, e.getMessage(), e);
            incidents.saveFailure(incidentId, incident.revision(), e.getClass().getSimpleName() + ": " + e.getMessage());
            return;
        }
        afterAnalysis(incident);
    }

    // Комментарий получают все проблемы каскада. Для Telegram выбираем ровно одно событие источника.
    static String analysisComment(Incident incident, AnalysisResult result) {
        String summary = result.explanation().summary();
        String source = result.topSuspect();
        if (source == null || summary == null) return summary;
        var event = incident.problems().stream()
                .filter(p -> p.hostNames().equals(List.of(source)))
                .findFirst();
        if (event.isEmpty()) return summary;

        String route = "[source:" + source + ":" + event.get().eventId() + "] ";
        var evidence = new StringBuilder();
        result.deviations().stream().filter(d -> source.equals(d.host())).limit(3).forEach(d -> {
            // Длинные подписи не должны вытеснить значения остальных метрик.
            evidence.append("\n• ").append(ZabbixApi.truncate(String.valueOf(d.metric()), 180))
                    .append(": ").append("%.3g → %.3g".formatted(d.expected(), d.actual()));
            if (d.units() != null && !d.units().isBlank()) {
                evidence.append(" ").append(ZabbixApi.truncate(d.units(), 32));
            }
        });
        int available = AnalysisCommentDelivery.BODY_LIMIT - route.length() - evidence.length();
        return route + ZabbixApi.truncate(summary, available) + evidence;
    }

    /** Запись в Zabbix — отдельно: её ошибка не отменяет уже сохранённый разбор. */
    private void afterAnalysis(Incident incident) {
        try {
            var current = incidents.find(incident.id());
            if (current.isPresent() && current.get().revision() == incident.revision()) {
                for (var pair : causes.recommend(current.get())) {
                    try {
                        zabbix.markSymptom(pair.symptomEventId(), pair.causeEventId());
                    } catch (RuntimeException e) {
                        LOG.warn("Не удалось связать {}: {}", pair, e.getMessage());
                    }
                }
            }
        } catch (RuntimeException e) {
            LOG.warn("Ошибка выбора симптомов для {}: {}", incident.id(), e.getMessage());
        }
        try {
            comments.deliver(incident.id());
        } catch (RuntimeException e) {
            LOG.warn("Доставка комментариев инцидента {} отложена: {}", incident.id(), e.getMessage());
        }
    }
}
