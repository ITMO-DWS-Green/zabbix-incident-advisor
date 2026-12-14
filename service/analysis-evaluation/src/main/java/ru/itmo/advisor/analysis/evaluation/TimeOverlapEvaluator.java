package ru.itmo.advisor.analysis.evaluation;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import ru.itmo.advisor.analysis.evaluation.IncidentMatcher.FaultWindow;
import ru.itmo.advisor.analysis.evaluation.IncidentMatcher.TimedIncident;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.EvaluationReport;
import ru.itmo.advisor.domain.model.EvaluationReport.Candidate;
import ru.itmo.advisor.domain.model.EvaluationReport.MatchStatus;
import ru.itmo.advisor.domain.model.FaultLabel;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.TimeWindow;
import ru.itmo.advisor.domain.port.QualityEvaluator;

/** Временное совпадение начала инцидента с полуинтервалом [start, end + 2 минуты). */
public class TimeOverlapEvaluator implements QualityEvaluator {

    private static final Duration GRACE = Duration.ofMinutes(2);
    private static final Comparator<FaultLabel> LABEL_ORDER = Comparator.comparing(FaultLabel::start)
            .thenComparing(FaultLabel::end)
            .thenComparing(FaultLabel::scenarioId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(FaultLabel::faultId, Comparator.nullsFirst(Comparator.naturalOrder()))
            .thenComparing(FaultLabel::type, Comparator.nullsFirst(Comparator.naturalOrder()));

    @Override
    public EvaluationReport evaluate(List<FaultLabel> labels, List<Incident> incidents) {
        return evaluateInternal(labels, incidents, null);
    }

    @Override
    public EvaluationReport evaluate(List<FaultLabel> labels, List<Incident> incidents, TimeWindow observationWindow) {
        Objects.requireNonNull(observationWindow, "observationWindow");
        if (observationWindow.from() == null || observationWindow.to() == null
                || !observationWindow.from().isBefore(observationWindow.to())) {
            throw new IllegalArgumentException("Окно наблюдения должно быть непустым полуинтервалом");
        }
        return evaluateInternal(labels, incidents, observationWindow);
    }

    private EvaluationReport evaluateInternal(List<FaultLabel> labels, List<Incident> incidents,
                                               TimeWindow observationWindow) {
        Objects.requireNonNull(labels, "labels");
        Objects.requireNonNull(incidents, "incidents");
        for (FaultLabel label : labels) {
            Objects.requireNonNull(label, "label");
            if (label.start() == null || label.end() == null || label.end().isBefore(label.start())) {
                throw new IllegalArgumentException("Некорректное окно сбоя");
            }
        }
        Set<UUID> ids = new HashSet<>();
        for (Incident incident : incidents) {
            Objects.requireNonNull(incident, "incident");
            if (incident.id() == null || incident.startedAt() == null || !ids.add(incident.id())) {
                throw new IllegalArgumentException("Инциденты должны иметь уникальные id и время начала");
            }
        }
        List<FaultLabel> orderedLabels = labels.stream().sorted(LABEL_ORDER).toList();
        List<FaultWindow> windows = new ArrayList<>(orderedLabels.size());
        for (FaultLabel label : orderedLabels) {
            windows.add(new FaultWindow(windows.size(), label.start(), label.end().plus(GRACE)));
        }
        List<TimedIncident> advisor = timedIncidents(incidents, Incident::startedAt, observationWindow);
        List<TimedIncident> triggers = timedIncidents(advisor.stream().map(TimedIncident::incident).toList(),
                TimeOverlapEvaluator::firstTrigger, observationWindow);
        TimedIncident[] advisorPairs = IncidentMatcher.match(windows,
                advisor.stream().filter(i -> hasAnalysis(i.incident())).toList());
        TimedIncident[] triggerPairs = IncidentMatcher.match(windows, triggers);
        Candidates advisorCandidates = candidates(windows, advisor);
        Candidates triggerCandidates = candidates(windows, triggers);

        List<EvaluationReport.Row> rows = new ArrayList<>(orderedLabels.size());
        for (int index = 0; index < orderedLabels.size(); index++) {
            FaultLabel label = orderedLabels.get(index);
            rows.add(row(label, index, advisorPairs[index], advisorCandidates,
                    triggerBaseline(label, index, triggerPairs[index], triggerCandidates)));
        }
        List<String> outside = observationWindow == null ? null : advisorCandidates.outside(advisor);
        List<String> baselineOutside = observationWindow == null ? null : triggerCandidates.outside(triggers);
        return EvaluationReport.summarize(rows, outside, baselineOutside);
    }

    private static List<TimedIncident> timedIncidents(List<Incident> incidents, Function<Incident, Instant> time,
                                                       TimeWindow observationWindow) {
        return incidents.stream().map(i -> new TimedIncident(i, time.apply(i)))
                .filter(i -> i.time() != null && (observationWindow == null || observationWindow.contains(i.time())))
                .sorted(TimedIncident.ORDER).toList();
    }

    private static Candidates candidates(List<FaultWindow> windows, List<TimedIncident> incidents) {
        Map<UUID, Integer> occurrences = new HashMap<>();
        List<List<TimedIncident>> byFault = new ArrayList<>(windows.size());
        for (FaultWindow window : windows) {
            List<TimedIncident> candidates = incidents.stream().filter(i -> window.contains(i.time())).toList();
            byFault.add(candidates);
            for (TimedIncident candidate : candidates) {
                occurrences.merge(candidate.incident().id(), 1, Integer::sum);
            }
        }
        return new Candidates(byFault, occurrences);
    }

    private record Candidates(List<List<TimedIncident>> byFault, Map<UUID, Integer> occurrences) {
        boolean isShared(TimedIncident candidate) {
            return occurrences.getOrDefault(candidate.incident().id(), 0) > 1;
        }

        List<String> outside(List<TimedIncident> incidents) {
            return incidents.stream().map(i -> i.incident().id()).filter(id -> !occurrences.containsKey(id))
                    .map(UUID::toString).toList();
        }
    }

    private static EvaluationReport.Row row(FaultLabel label, int index, TimedIncident selected,
                                            Candidates matches, EvaluationReport.TriggerBaseline triggerBaseline) {
        Candidate answer = selected == null ? null : candidate(label, selected.incident(), false);
        List<Candidate> candidates = matches.byFault().get(index).stream()
                .map(i -> i == selected ? answer : candidate(label, i.incident(), selected == null && matches.isShared(i)))
                .toList();
        MatchStatus status;
        if (answer != null) {
            status = MatchStatus.MATCHED;
        } else if (candidates.isEmpty()) {
            status = MatchStatus.NO_INCIDENT;
        } else {
            status = candidates.stream().anyMatch(Candidate::ambiguous) ? MatchStatus.AMBIGUOUS : MatchStatus.NO_ANALYSIS;
        }
        String baselineSource = selected == null ? null : baselineSource(selected.incident());
        return new EvaluationReport.Row(label.faultId(), label.type(), label.source(),
                answer == null ? null : answer.predictedSource(), answer == null ? null : answer.rankOfExpected(),
                answer == null ? null : answer.incidentId(), status, candidates, label.scenarioId(),
                selected == null ? null : timeToAnswer(label, selected.incident()), baselineSource,
                correctSource(label, baselineSource), triggerBaseline, null);
    }

    private static Duration timeToAnswer(FaultLabel label, Incident selected) {
        var completedAt = selected.analysis().algorithmVersion() == null
                ? selected.analysis().completedAt() : selected.analysis().firstCompletedAt();
        return completedAt == null || completedAt.isBefore(selected.startedAt()) ? null
                : Duration.between(label.start(), completedAt);
    }

    private static EvaluationReport.TriggerBaseline triggerBaseline(FaultLabel label, int index, TimedIncident selected,
                                                                     Candidates matches) {
        if (selected == null) {
            boolean ambiguous = matches.byFault().get(index).stream().anyMatch(matches::isShared);
            return new EvaluationReport.TriggerBaseline(ambiguous
                    ? EvaluationReport.Outcome.AMBIGUOUS : EvaluationReport.Outcome.NO_INCIDENT,
                    null, null, null, null);
        }
        String source = baselineSource(selected.incident());
        return new EvaluationReport.TriggerBaseline(source == null
                ? EvaluationReport.Outcome.UNCERTAIN : EvaluationReport.Outcome.ANSWERED,
                selected.incident().id().toString(), source, correctSource(label, source),
                Duration.between(label.start(), selected.time()));
    }

    private static Boolean correctSource(FaultLabel label, String source) {
        return source == null || label.source() == null || label.source().isBlank() ? null : source.equals(label.source());
    }

    private static Instant firstTrigger(Incident incident) {
        return incident.problems().stream().map(Problem::startedAt).filter(Objects::nonNull)
                .min(Comparator.naturalOrder()).orElse(null);
    }

    private static String baselineSource(Incident incident) {
        if (incident.problems().isEmpty() || incident.problems().stream().anyMatch(p -> p.startedAt() == null)) {
            return null;
        }
        var firstTime = incident.problems().stream().map(Problem::startedAt).min(Comparator.naturalOrder()).orElseThrow();
        Set<String> hosts = new HashSet<>();
        for (Problem problem : incident.problems()) {
            if (!firstTime.equals(problem.startedAt())) {
                continue;
            }
            if (problem.hosts().isEmpty()) {
                return null;
            }
            for (HostRef host : problem.hosts()) {
                if (host.host() == null || host.host().isBlank()) {
                    return null;
                }
                hosts.add(host.host());
            }
        }
        return hosts.size() == 1 ? hosts.iterator().next() : null;
    }

    private static boolean hasAnalysis(Incident incident) {
        return incident.analysisStatus() == AnalysisStatus.DONE && incident.analysis() != null;
    }

    private static Candidate candidate(FaultLabel label, Incident incident, boolean ambiguous) {
        if (!hasAnalysis(incident)) {
            return new Candidate(incident.id().toString(), ambiguous, false, null, null);
        }
        var analysis = incident.analysis();
        List<String> ranked = analysis.suspects().stream().map(Suspect::serviceSource).toList();
        if (analysis.diagnosis() != null) {
            ranked = ranked.stream().filter(Objects::nonNull).distinct().toList();
        }
        int position = label.source() == null || label.source().isBlank() ? -1 : ranked.indexOf(label.source());
        String source = analysis.topSuspect();
        Integer rank = position < 0 ? null : Math.max(source == null ? 2 : 1, position + 1);
        return new Candidate(incident.id().toString(), ambiguous, true, source, rank);
    }
}
