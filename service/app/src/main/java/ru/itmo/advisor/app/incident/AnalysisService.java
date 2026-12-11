package ru.itmo.advisor.app.incident;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import ru.itmo.advisor.app.config.AdvisorProperties;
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

/**
 * Конвейер разбора — только порядок шагов, без логики:
 * граф → данные → отклонения метрик → логи → подозреваемые → объяснение → сохранить →
 * комментарий к каждой проблеме инцидента в Zabbix → причина и симптомы.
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
    private final AdvisorProperties props;
    private final Clock clock;

    public AnalysisService(IncidentRepository incidents, ContextSource source, ServiceGraphProvider graphs,
                           MetricDeviationDetector detector, LogEvidenceExtractor logExtractor, SuspectRanker ranker,
                           ExplanationWriter writer, CauseSymptomPolicy causes, ZabbixWriter zabbix,
                           AdvisorProperties props, Clock clock) {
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
    }

    public void analyze(UUID incidentId) {
        Incident incident = incidents.claimAnalysis(incidentId).orElse(null);
        if (incident == null) {
            return;
        }
        AnalysisResult result;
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
            result = new AnalysisResult(completedAt, context.scope(), suspects, deviations, logs, explanation,
                    completedAt, graphSnapshot, context.episode(), calls, Diagnosis.from(suspects), firstCompletedAt, ALGORITHM_VERSION);
            if (!incidents.saveAnalysis(incidentId, result)) return;
            LOG.info("Разобран инцидент {} ({}, проблем: {}): источник {}", incidentId, incident.triggerName(),
                    incident.problems().size(), result.topSuspect());
        } catch (RuntimeException e) {
            LOG.warn("Разбор инцидента {} не удался: {}", incidentId, e.getMessage(), e);
            incidents.saveFailure(incidentId, incident.revision(), e.getClass().getSimpleName() + ": " + e.getMessage());
            return;
        }
        afterAnalysis(incident, result);
    }

    /** Запись в Zabbix — отдельно: её ошибка не отменяет уже сохранённый разбор. */
    private void afterAnalysis(Incident incident, AnalysisResult result) {
        incident.problemEventIds().forEach(eventId -> comment(eventId, result));
        try {
            causes.causeOf(incident, incidents.findOpen()).ifPresent(cause -> {
                zabbix.markSymptom(incident.problemEventId(), cause);
                LOG.info("Проблема {} помечена симптомом {}", incident.problemEventId(), cause);
            });
        } catch (RuntimeException e) {
            LOG.warn("Причина и симптомы для {} не записаны: {}", incident.problemEventId(), e.getMessage());
        }
    }

    private void comment(long eventId, AnalysisResult result) {
        if (!props.zabbix().comment() || result.explanation() == null) {
            return;
        }
        try {
            zabbix.comment(eventId, COMMENT_PREFIX + result.explanation().summary());
        } catch (RuntimeException e) {
            LOG.warn("Комментарий к проблеме {} не записан: {}", eventId, e.getMessage());
        }
    }
}
