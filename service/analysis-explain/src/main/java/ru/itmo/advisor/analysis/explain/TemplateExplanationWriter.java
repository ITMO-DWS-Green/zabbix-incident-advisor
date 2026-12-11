package ru.itmo.advisor.analysis.explain;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import ru.itmo.advisor.domain.model.AnswerKind;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.EpisodeAnalysis;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.port.ExplanationWriter;
import ru.itmo.advisor.domain.port.LlmClient;

/** Формирует объяснение из фактов разбора. LLM может выбрать доказательство для краткого вывода. */
public class TemplateExplanationWriter implements ExplanationWriter {

    private static final Logger LOG = System.getLogger(TemplateExplanationWriter.class.getName());
    private static final String SYSTEM = """
            Выбери из списка доказательство, которое лучше всего обосновывает указанный вероятный источник сбоя.
            Ответь только номером одного из предложенных вариантов. Не добавляй факты, пояснения и разметку.
            """;

    private final LlmClient llm;

    public TemplateExplanationWriter(LlmClient llm) {
        this.llm = llm;
    }

    @Override
    public Explanation write(IncidentContext context, List<Suspect> suspects, List<MetricDeviation> deviations,
                             List<LogEvidence> logs) {
        var diagnosis = Diagnosis.from(suspects);
        String reasons = suspects.isEmpty() ? "" : " " + String.join("; ", suspects.getFirst().reasons());
        boolean singleSource = diagnosis.kind() == Diagnosis.Kind.SERVICE;
        String summary = switch (diagnosis.kind()) {
            case INSUFFICIENT_DATA -> suspects.isEmpty()
                    ? noSource(context.episode())
                    : "Недостаточно данных для локализации сбоя." + reasons;
            case ALTERNATIVES -> "Равносильные гипотезы: " + String.join(", ", diagnosis.alternatives()) + ".";
            case PATH -> "Гипотеза — путь " + diagnosis.alternatives().getFirst() + "." + reasons;
            case SERVICE -> sourceSummary(diagnosis.source()) + reasons;
        };
        if (!suspects.isEmpty() && suspects.stream().allMatch(s -> s.hypothesis() == null)) {
            AnswerKind answer = AnswerKind.classify(suspects);
            summary = legacySummary(suspects, answer);
            singleSource = singleSource && answer == AnswerKind.SINGLE_SOURCE;
        }
        String revision = context.episode() == null ? "" : " Версия " + context.episode().revision() + ".";
        String details = facts(context, suspects, deviations, logs) + episodeDetails(context.episode());
        var template = new Explanation(summary + revision, details, "template");
        if (!singleSource || !llm.enabled()) {
            return template;
        }

        List<String> options = evidenceOptions(suspects.getFirst(), deviations, logs);
        if (options.isEmpty()) {
            return template;
        }
        String sourceSummary = sourceSummary(diagnosis.source());
        var prompt = new StringBuilder(sourceSummary).append("\nДоказательства:\n");
        for (int i = 0; i < options.size(); i++) {
            prompt.append(i + 1).append(") ").append(options.get(i)).append('\n');
        }
        Set<String> sensitive = new HashSet<>(context.scope());
        sensitive.addAll(context.incident().hostNames());
        suspects.forEach(s -> sensitive.add(s.host()));
        var request = LlmClient.Request.of("explain", SYSTEM, prompt.toString(), sensitive);

        LlmClient.Response response;
        try {
            response = llm.complete(request);
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Объяснение сформировано по шаблону после ошибки LLM: {0}",
                    e.getClass().getSimpleName());
            return template;
        }
        if (response == null || response.text() == null || response.text().isBlank()) {
            LOG.log(Level.WARNING, "Объяснение сформировано по шаблону после пустого ответа LLM");
            return template;
        }
        String selection = response.text().strip();
        for (int i = 0; i < options.size(); i++) {
            if (selection.equals(Integer.toString(i + 1))) {
                return new Explanation(sourceSummary + " " + options.get(i) + revision, details, response.model());
            }
        }
        LOG.log(Level.WARNING, "Объяснение сформировано по шаблону: LLM не вернула номер из списка");
        return template;
    }

    private static List<String> evidenceOptions(Suspect source, List<MetricDeviation> deviations, List<LogEvidence> logs) {
        List<String> options = new ArrayList<>(3);
        source.reasons().stream().filter(reason -> !reason.isBlank()).findFirst().ifPresent(options::add);
        deviations.stream().filter(d -> source.host().equals(d.host())).findFirst().ifPresent(d -> {
            String units = d.units() == null || d.units().isBlank() ? "" : " " + d.units();
            options.add("Метрика «" + d.metric() + "»: обычно " + d.expected() + units + ", стало " + d.actual() + units);
        });
        logs.stream().filter(l -> source.host().equals(l.host())).filter(LogEvidence::supportsRanking)
                .filter(l -> l.pattern() != null && !l.pattern().isBlank()).findFirst()
                .ifPresent(l -> options.add("Число строк в журнале по шаблону «" + l.pattern() + "»: " + l.count()));
        options.replaceAll(text -> {
            String line = text.strip().replaceAll("\\R\\s*", " ");
            return line.matches(".*[.!?]") ? line : line + ".";
        });
        return options;
    }

    private static String noSource(EpisodeAnalysis episode) {
        if (episode != null) {
            var uncertain = episode.metricAssessments().stream().filter(a -> a.status() == MetricAssessment.Status.INSUFFICIENT_DATA
                    || a.status() == MetricAssessment.Status.BASELINE_CONFLICT).findFirst();
            if (uncertain.isPresent()) return "Источник не определён. " + uncertain.get().reason() + ".";
        }
        return "Недостаточно данных для определения источника.";
    }

    private static String episodeDetails(EpisodeAnalysis e) {
        if (e == null) return "";
        var text = new StringBuilder("\n\nВерсия ").append(e.revision()).append(", события Zabbix ")
                .append(e.problemEventIds()).append(".\nИстория от ").append(e.loadWindow().from())
                .append(" до ").append(e.loadWindow().to()).append(". Норма до ").append(e.baselineWindow().to())
                .append(", поиск симптомов с ").append(e.symptomWindow().from()).append(".\n");
        e.previous().forEach(r -> text.append("Возможный ")
                .append(r.kind().equals("POSSIBLE_FLAPPING") ? "дребезг" : "повтор")
                .append(", эпизод ").append(r.incidentId()).append(". ").append(r.reason()).append(".\n"));
        e.contextOnly().stream().filter(s -> s.observations() > 0).forEach(s -> text.append("Только контекст. ")
                .append(s.host()).append(" / ").append(s.itemId()).append(s.pattern() == null ? "" : " / " + s.pattern())
                .append(", эпизод ").append(s.incidentId()).append(", от ").append(s.interval().from())
                .append(" до ").append(s.interval().to()).append(", наблюдений ").append(s.observations())
                .append(". ").append(s.reason()).append(".\n"));
        for (var assessment : e.metricAssessments()) {
            if (assessment.status() == MetricAssessment.Status.INSUFFICIENT_DATA
                    || assessment.status() == MetricAssessment.Status.BASELINE_CONFLICT) {
                text.append("Норма метрики ").append(assessment.host()).append(" / ").append(assessment.metric())
                        .append(" не подтверждена. ").append(assessment.reason()).append(".\n");
            }
        }
        return text.toString();
    }

    /** Первая фраза объяснения зависит от машинного вида ответа, а не только от наличия списка. */
    private static String legacySummary(List<Suspect> suspects, AnswerKind answer) {
        return switch (answer) {
            case SINGLE_SOURCE -> sourceSummary(suspects.getFirst().host()) + " "
                    + String.join("; ", suspects.getFirst().reasons());
            case MULTIPLE_HYPOTHESES -> "Несколько версий источника: "
                    + suspects.stream()
                            .filter(s -> s.score() >= suspects.getFirst().score() - AnswerKind.ALTERNATIVE_DELTA)
                            .map(Suspect::host)
                            .collect(Collectors.joining(", ")) + ".";
            case INSUFFICIENT_DATA -> "Источник не определён: недостаточно данных для уверенного ответа.";
        };
    }

    private static String sourceSummary(String host) {
        return "Вероятный источник — " + host + ".";
    }

    private static String facts(IncidentContext context, List<Suspect> suspects, List<MetricDeviation> deviations,
                                List<LogEvidence> logs) {
        StringBuilder sb = new StringBuilder();
        sb.append("Проблема: ").append(context.incident().triggerName()).append('\n');
        sb.append("Сервисы в разборе: ").append(String.join(", ", context.scope())).append("\n\n");
        sb.append("Подозреваемые:\n");
        suspects.forEach(s -> sb.append("- ").append(location(s)).append(", отклонение с ").append(s.firstDeviationAt())
                .append(": ").append(String.join("; ", s.reasons())).append('\n'));
        sb.append("\nОтклонения метрик:\n");
        deviations.forEach(d -> sb.append("- ").append(d.host()).append(" / ").append(d.metric())
                .append(": обычно ").append(d.expected()).append(", стало ").append(d.actual())
                .append(" с ").append(d.startedAt()).append('\n'));
        if (!logs.isEmpty()) {
            sb.append("\nЛоги:\n");
            sb.append(logs.stream().map(l -> "- " + l.host() + ": " + l.example() + " (" + l.count() + " раз)" + comparison(l))
                    .collect(Collectors.joining("\n")));
        }
        return sb.toString();
    }

    private static String location(Suspect suspect) {
        if (suspect.hypothesis() == null) return suspect.host();
        var h = suspect.hypothesis();
        return switch (h.location()) {
            case SERVICE -> suspect.host();
            case PATH -> "путь " + suspect.host() + " → " + h.target();
            case INSUFFICIENT_DATA -> "недостаточно данных по " + suspect.host();
        };
    }

    private static String comparison(LogEvidence log) {
        var a = log.assessment();
        if (a == null) return "";
        return ". " + a.reason() + ". Фон " + period(a.baseline()) + ", в эпизоде " + period(a.observed())
                + ". " + a.limitation();
    }

    private static String period(LogEvidence.Period p) {
        String value = "%d за %.1f с".formatted(p.count(), p.seconds());
        if (p.perMinute() != null) value += " (%.2f/мин)".formatted(p.perMinute());
        if (p.linesPerRequest() != null) value += ", %.3f строк/запрос".formatted(p.linesPerRequest());
        if (p.serverErrorFraction() != null) value += ", %.2f%% запросов с 5xx".formatted(100 * p.serverErrorFraction());
        return value;
    }
}
