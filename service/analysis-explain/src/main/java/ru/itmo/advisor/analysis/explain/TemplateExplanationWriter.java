package ru.itmo.advisor.analysis.explain;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import ru.itmo.advisor.domain.model.Diagnosis;
import ru.itmo.advisor.domain.model.AnswerKind;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.EpisodeAnalysis;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.port.ExplanationWriter;
import ru.itmo.advisor.domain.port.LlmClient;

/**
 * Идея 3, образец: собирает факты в текст по шаблону. Если LLM включена — просит её
 * переписать те же факты понятнее, не добавляя новых.
 *
 * <p>TODO идея 3: промпт, формат ссылок на графики и строки, проверка, что LLM не выдумала фактов.
 */
public class TemplateExplanationWriter implements ExplanationWriter {

    private static final String SYSTEM = """
            Ты помогаешь дежурному инженеру. Перепиши факты о сбое коротко и по-русски.
            Используй только переданные факты, ничего не добавляй. Первая фраза — локализация сбоя или указание, что данных недостаточно.
            Сохраняй различие между гипотезой о сервисе и гипотезой о пути вызова.
            """;

    private final LlmClient llm;

    public TemplateExplanationWriter(LlmClient llm) {
        this.llm = llm;
    }

    @Override
    public Explanation write(IncidentContext context, List<Suspect> suspects, List<MetricDeviation> deviations,
                             List<LogEvidence> logs) {
        String facts = facts(context, suspects, deviations, logs);
        var diagnosis = Diagnosis.from(suspects);
        String reasons = suspects.isEmpty() ? "" : " " + String.join("; ", suspects.getFirst().reasons());
        String summary = switch (diagnosis.kind()) {
            case INSUFFICIENT_DATA -> suspects.isEmpty()
                    ? noSource(context.episode())
                    : "Недостаточно данных для локализации сбоя." + reasons;
            case ALTERNATIVES -> "Равносильные гипотезы: " + String.join(", ", diagnosis.alternatives()) + ".";
            case PATH -> "Гипотеза — путь " + diagnosis.alternatives().getFirst() + "." + reasons;
            case SERVICE -> "Вероятный источник — " + diagnosis.source() + "." + reasons;
        };
        if (!suspects.isEmpty() && suspects.stream().allMatch(s -> s.hypothesis() == null)) {
            summary = summary(suspects);
        }
        String intervals = episodeDetails(context.episode());
        String revision = context.episode() == null ? "" : " Версия " + context.episode().revision() + ".";
        if (diagnosis.kind() == Diagnosis.Kind.INSUFFICIENT_DATA || !llm.enabled()) {
            return new Explanation(summary + revision, facts + intervals, "template");
        }
        Set<String> sensitive = new HashSet<>(context.scope());
        var response = llm.complete(LlmClient.Request.of("explain", SYSTEM, facts, sensitive));
        String visibleSummary = diagnosis.kind() == Diagnosis.Kind.SERVICE ? firstSentences(response.text()) : summary;
        return new Explanation(visibleSummary + revision, response.text() + intervals, response.model());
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
    private static String summary(List<Suspect> suspects) {
        if (suspects.isEmpty()) {
            return "Недостаточно данных для определения источника.";
        }
        return switch (AnswerKind.classify(suspects)) {
            case SINGLE_SOURCE -> "Вероятный источник — " + suspects.get(0).host() + ". "
                    + String.join("; ", suspects.get(0).reasons());
            case MULTIPLE_HYPOTHESES -> "Несколько версий источника: "
                    + suspects.stream()
                            .filter(s -> s.score() >= suspects.get(0).score() - AnswerKind.ALTERNATIVE_DELTA)
                            .map(Suspect::host)
                            .collect(Collectors.joining(", ")) + ".";
            case INSUFFICIENT_DATA -> "Источник не определён: недостаточно данных для уверенного ответа.";
        };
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

    private static String firstSentences(String text) {
        String[] parts = text.split("(?<=[.!?])\\s+");
        return String.join(" ", List.of(parts).subList(0, Math.min(2, parts.length)));
    }
}
