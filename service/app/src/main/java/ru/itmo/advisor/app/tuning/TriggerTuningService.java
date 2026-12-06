package ru.itmo.advisor.app.tuning;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import ru.itmo.advisor.analysis.metrics.ThresholdReplay;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.AnalysisLocks;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricSeries.Point;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;

@Service
public class TriggerTuningService {
    private static final int EVENT_LIMIT = 20;
    private static final String UNSUPPORTED = "Для этого триггера подбор порога недоступен. "
            + "Поддерживаются отдельные числовые сравнения last и avg с постоянным порогом.";
    private static final String NO_GAIN = "В последних 20 срабатываниях недостаточно данных о более раннем "
            + "пересечении порога в разобранных инцидентах.";

    private final ZabbixApi zabbix;
    private final ZabbixWriter writer;
    private final IncidentRepository incidents;
    private final AnalysisLocks locks;
    private final AdvisorProperties.Analysis config;
    private final ObjectMapper json;

    public TriggerTuningService(ZabbixApi zabbix, ZabbixWriter writer, IncidentRepository incidents,
                                AnalysisLocks locks, AdvisorProperties properties, ObjectMapper json) {
        this.zabbix = zabbix;
        this.writer = writer;
        this.incidents = incidents;
        this.locks = locks;
        this.config = properties.analysis();
        this.json = json;
    }

    public record Proposal(String triggerId, String name, String itemId, String host, String metric, String units,
                           String currentExpression, String proposedExpression, ThresholdReplay.Estimate estimate) { }
    public record Preview(Proposal proposal, UUID version, String message) {
        static Preview unavailable(String reason) { return new Preview(null, null, reason); }
    }

    public Preview forEvent(String eventId) {
        return zabbix.events(List.of(eventId)).stream()
                .filter(e -> eventId.equals(e.eventid()) && e.source() == 0 && e.object() == 0 && e.value() == 1)
                .findFirst().flatMap(e -> rule(e.objectid())).map(this::preview)
                .orElseGet(() -> Preview.unavailable(UNSUPPORTED));
    }

    private Optional<ThresholdRule> rule(String triggerId) {
        return zabbix.thresholdTrigger(triggerId).stream().filter(t -> triggerId.equals(t.triggerid()))
                .findFirst().flatMap(ThresholdRule::from);
    }

    private Preview preview(ThresholdRule rule) {
        Map<Long, Event> events = zabbix.triggerProblemEvents(rule.triggerId(), EVENT_LIMIT).stream()
                .collect(Collectors.toMap(e -> Long.parseLong(e.eventid()), Function.identity()));
        var episodes = new ArrayList<ThresholdReplay.Episode>();
        for (Incident incident : incidents.analyzedByEventIds(List.copyOf(events.keySet()))) {
            // A cascade or repeated problem in one incident is one observation.
            incident.problems().stream().map(p -> events.get(p.eventId())).filter(Objects::nonNull)
                    .findFirst().flatMap(event -> episode(rule, incident, event)).ifPresent(episodes::add);
        }
        var replay = new ThresholdReplay(rule.operator(), Double.parseDouble(rule.literal()), rule.windowSeconds());
        return replay.estimate(episodes).map(estimate -> {
            var proposal = new Proposal(rule.triggerId(), rule.name(), rule.itemId(), rule.host(), rule.metric(),
                    rule.units(), rule.expression(rule.literal()), rule.expression(estimate.threshold()), estimate);
            try {
                // Equality token for the exact values, configuration and evidence shown to the engineer.
                return new Preview(proposal, UUID.nameUUIDFromBytes(json.writeValueAsBytes(proposal)), null);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Не удалось сформировать предложение порога", e);
            }
        }).orElseGet(() -> Preview.unavailable(NO_GAIN));
    }

    private Optional<ThresholdReplay.Episode> episode(ThresholdRule rule, Incident incident, Event event) {
        Instant alarm = Instant.ofEpochSecond(event.clock(), event.ns());
        Instant onset = incident.analysis().deviations().stream()
                .filter(d -> rule.itemId().equals(d.itemId()) && rule.host().equals(d.host()))
                .filter(d -> rule.operator().startsWith(">") ? d.actual() > d.expected() : d.actual() < d.expected())
                .map(MetricDeviation::startedAt).filter(t -> t != null && !t.isAfter(alarm)).min(Instant::compareTo)
                .orElse(null);
        if (onset == null) return Optional.empty();

        var attribution = incident.analysis().episode();
        var legacyWindow = new TimeWindow(incident.startedAt().minus(config.lookback()), alarm);
        var baseline = attribution == null ? new TimeWindow(legacyWindow.from(),
                IncidentContext.symptomStart(legacyWindow, incident.startedAt())) : attribution.baselineWindow();
        if (onset.isBefore(baseline.to())) return Optional.empty();
        Instant from = baseline.from().minusSeconds(rule.windowSeconds());
        if (attribution == null) {
            if (!incidents.history(new TimeWindow(from, alarm), List.of(rule.host()), incident.id()).isEmpty()) {
                return Optional.empty();
            }
        } else if (attribution.revision() != incident.revision() || !attribution.symptomWindow().contains(onset)
                || attribution.contextOnly().stream().anyMatch(s -> rule.itemId().equals(s.itemId())
                && "METRIC".equals(s.kind()) && s.interval().to().isAfter(from) && !s.interval().from().isAfter(alarm))) {
            return Optional.empty();
        }
        var rows = zabbix.history(rule.type(), List.of(rule.itemId()), from, alarm, config.historyLimit() + 1);
        if (rows.size() > config.historyLimit()) return Optional.empty();
        var points = rows.stream().filter(r -> rule.itemId().equals(r.itemid()))
                .map(r -> new Point(Instant.ofEpochSecond(r.clock(), r.ns()), r.asDouble())).toList();
        return Optional.of(new ThresholdReplay.Episode(incident.id(), event.eventid(), baseline, onset, alarm, points));
    }

    public boolean apply(String triggerId, UUID version) {
        var lock = locks.tryAcquireTrigger(triggerId);
        if (lock.isEmpty()) return false;
        var lease = lock.get();
        try (lease) {
            var current = rule(triggerId);
            if (current.isEmpty()) return false;
            Preview fresh = preview(current.get());
            if (!version.equals(fresh.version()) || !current.equals(rule(triggerId))) return false;
            writer.updateTrigger(triggerId, Map.of("expression", fresh.proposal().proposedExpression()));
            return true;
        }
    }
}
