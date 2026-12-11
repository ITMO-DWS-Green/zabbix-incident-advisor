package ru.itmo.advisor.app.evaluation;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.UUID;
import ru.itmo.advisor.domain.model.EvaluationReport;
import ru.itmo.advisor.domain.model.FaultLabel;

/** Only the evaluator's inputs, not the original incident or analysis payload. */
public record EvaluationRun(UUID id, Instant createdAt, Instant from, Instant to, int schemaVersion,
                            String methodologyVersion, String scope, List<FaultLabel> labels,
                            List<IncidentInput> incidents, EvaluationReport report, String algorithmVersion) {
    public EvaluationRun(UUID id, Instant createdAt, Instant from, Instant to, int schemaVersion,
                         String methodologyVersion, String scope, List<FaultLabel> labels,
                         List<IncidentInput> incidents, EvaluationReport report) {
        this(id, createdAt, from, to, schemaVersion, methodologyVersion, scope, labels, incidents, report, null);
    }

    public EvaluationRun {
        labels = List.copyOf(labels);
        incidents = List.copyOf(incidents);
    }

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public List<String> getAlgorithmVersions() {
        return incidents.stream().map(IncidentInput::algorithmVersion).filter(Objects::nonNull)
                .distinct().sorted().toList();
    }

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public Map<String, ScenarioMetrics> getScenarioMetrics() {
        if (report == null || !("time-overlap-v2".equals(methodologyVersion)
                || "time-overlap-v3".equals(methodologyVersion))) {
            return Map.of();
        }
        return report.rows().stream().filter(row -> row.scenarioId() != null)
                .collect(Collectors.groupingBy(EvaluationReport.Row::scenarioId, Collectors.collectingAndThen(
                        Collectors.toList(), rows -> {
                            var summary = EvaluationReport.summarize(rows, null);
                            return new ScenarioMetrics(summary.advisor(), summary.baseline(), summary.byType());
                        })));
    }

    public record ScenarioMetrics(EvaluationReport.Metrics advisor, EvaluationReport.Metrics baseline,
                                  Map<String, EvaluationReport.ByType> byType) { }

    public record IncidentInput(UUID id, Instant startedAt, String analysisStatus, boolean analysisPresent,
                                Instant completedAt, List<String> rankedSources, List<ProblemInput> problems,
                                Instant firstCompletedAt, String algorithmVersion) {
        public IncidentInput(UUID id, Instant startedAt, String analysisStatus, boolean analysisPresent,
                             Instant completedAt, List<String> rankedSources, List<ProblemInput> problems) {
            this(id, startedAt, analysisStatus, analysisPresent, completedAt, rankedSources, problems, null, null);
        }
        public IncidentInput {
            rankedSources = Collections.unmodifiableList(new ArrayList<>(rankedSources));
            problems = List.copyOf(problems);
        }
    }

    public record ProblemInput(Instant startedAt, List<String> hosts) {
        public ProblemInput {
            hosts = Collections.unmodifiableList(new ArrayList<>(hosts));
        }
    }

    public record Summary(UUID id, Instant createdAt, Instant from, Instant to, int schemaVersion,
                          String methodologyVersion, String scope) { }
}
