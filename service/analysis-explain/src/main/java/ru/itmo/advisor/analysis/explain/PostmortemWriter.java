package ru.itmo.advisor.analysis.explain;

import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Feedback;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Suspect;

/** Черновик по сохранённым фактам инцидента и доступной инженеру истории Zabbix. */
public final class PostmortemWriter {
    private static final MathContext METRIC_PRECISION = new MathContext(4);
    private static final DateTimeFormatter UTC = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withZone(ZoneOffset.UTC);
    private static final Pattern WHITESPACE = Pattern.compile("[\\p{Z}\\p{Cc}]+");
    private static final Pattern MARKUP = Pattern.compile("([\\\\`*_\\[\\]<>|~&])");

    private PostmortemWriter() { }

    public enum ActivityType { ACTION, NOTICE, ADVISOR_COMMENT }

    public record Activity(long clock, String summary, String message, ActivityType type) {
        public Activity {
            Objects.requireNonNull(summary);
            Objects.requireNonNull(type);
        }
    }
    public record ProblemHistory(long eventId, boolean complete, List<Activity> entries) {
        public ProblemHistory {
            entries = List.copyOf(entries);
        }
    }

    private enum Kind { START, DEVIATION, PROBLEM, UPDATE, ADVISOR_COMMENT, NOTICE, RECOVERY, END }

    private record Row(Instant at, Kind kind, long eventId, String text, String message) {
        String heading() {
            return "- " + UTC.format(at) + " · " + (eventId == 0 ? "" : "#" + eventId + " · ") + text;
        }

        String line() {
            return heading() + (message == null || message.isBlank() ? "" : " · «" + message + "»");
        }
    }

    public static String write(Incident incident, List<Feedback> feedback, List<ProblemHistory> history) {
        AnalysisResult analysis = incident.analysis();
        if (incident.analysisStatus() != AnalysisStatus.DONE || analysis != null && analysis.episode() != null
                && analysis.episode().revision() != incident.revision()) {
            analysis = null;
        }
        var rows = new ArrayList<Row>();
        rows.add(new Row(incident.startedAt(), Kind.START, 0, "Начало инцидента", null));
        for (var problem : incident.problems()) {
            String name = "«" + text(problem.triggerName()) + "»";
            if (!problem.hosts().isEmpty()) name += " (" + text(String.join(", ", problem.hostNames())) + ")";
            rows.add(new Row(problem.startedAt(), Kind.PROBLEM, problem.eventId(), "Сработал триггер " + name, null));
            rows.add(new Row(problem.resolvedAt(), Kind.RECOVERY, problem.eventId(), "Восстановление " + name, null));
        }
        if (analysis != null) {
            for (var metric : analysis.deviations()) {
                String units = metric.units() == null || metric.units().isBlank() ? "" : " " + text(metric.units());
                String detail = "Отклонение метрики " + text(metric.host()) + " / " + text(metric.metric())
                        + " · обычно " + number(metric.expected()) + units + ", наблюдалось " + number(metric.actual()) + units;
                rows.add(new Row(metric.startedAt(), Kind.DEVIATION, 0, detail, null));
            }
        }
        for (var problem : history) {
            for (var entry : problem.entries()) {
                Kind kind = switch (entry.type()) {
                    case ACTION -> Kind.UPDATE;
                    case NOTICE -> Kind.NOTICE;
                    case ADVISOR_COMMENT -> Kind.ADVISOR_COMMENT;
                };
                rows.add(new Row(Instant.ofEpochSecond(entry.clock()), kind, problem.eventId(),
                        text(entry.summary()), text(entry.message())));
            }
        }
        rows.add(new Row(incident.resolvedAt(), Kind.END, 0, "Инцидент закрыт", null));
        // event.get датирует обновления с точностью до секунды. Внутри неё сначала показываем срабатывание.
        rows.sort(Comparator.comparing((Row r) -> r.at().truncatedTo(ChronoUnit.SECONDS))
                .thenComparing(Row::kind).thenComparingLong(Row::eventId).thenComparing(Row::text)
                .thenComparing(Row::message, Comparator.nullsFirst(Comparator.naturalOrder())));

        var md = new StringBuilder("# Черновик пост-мортема — ").append(text(incident.triggerName()))
                .append("\n\nИнцидент ").append(incident.id()).append(" · время в UTC\n\n## Хронология\n\n");
        var advisorComments = new LinkedHashMap<String, Integer>();
        for (var row : rows) {
            if (row.kind() == Kind.ADVISOR_COMMENT) {
                int n = advisorComments.computeIfAbsent(row.message(), ignored -> advisorComments.size() + 1);
                md.append(row.heading()).append(" · автокомментарий №").append(n);
            } else {
                md.append(row.line());
            }
            md.append('\n');
        }
        var missing = history.stream().filter(p -> !p.complete()).map(p -> "#" + p.eventId()).toList();
        if (!missing.isEmpty()) {
            md.append("\nИстория Zabbix доступна частично для проблем ").append(String.join(", ", missing)).append(".\n");
        }

        md.append("\n## Причина\n\n");
        if (analysis == null || analysis.suspects().isEmpty()) {
            md.append("Причина не установлена. ");
            md.append(analysis == null ? "Актуальный разбор отсутствует.\n" : "Разбор не выделил источник.\n");
        } else {
            var top = analysis.suspects().getFirst();
            md.append(hypothesis(top)).append('\n');
            for (var reason : top.reasons()) md.append("\n- Основание · ").append(text(reason));
            md.append('\n');
        }
        for (var f : feedback) {
            md.append("\nОценка инженера (").append(UTC.format(f.createdAt())).append(", ")
                    .append(text(f.author())).append(") · разбор отмечен как ")
                    .append(f.verdict() == Feedback.Verdict.CORRECT ? "верный" : "ошибочный");
            if (f.actualSource() != null && !f.actualSource().isBlank()) {
                md.append(", указан источник ").append(text(f.actualSource()));
            }
            if (f.comment() != null && !f.comment().isBlank()) md.append(" · ").append(text(f.comment()));
            md.append(".\n");
        }

        var elapsed = Duration.between(incident.startedAt(), incident.resolvedAt());
        md.append("\n## Влияние\n\nПроблем Zabbix — ").append(incident.problems().size())
                .append(". От первого срабатывания до последнего восстановления прошло ")
                .append(elapsed.toHours()).append(" ч ").append(elapsed.toMinutesPart()).append(" мин ")
                .append(elapsed.toSecondsPart()).append(" с.\n");
        var hosts = incident.hostNames().stream().distinct().map(PostmortemWriter::text).collect(Collectors.joining(", "));
        if (!hosts.isEmpty()) md.append("\nСрабатывания на хостах · ").append(hosts).append(".\n");
        md.append("\nВлияние на пользователей · требуется оценка инженера.\n\n## Что сделали\n\n");
        var actions = rows.stream().filter(row -> row.kind() == Kind.UPDATE).toList();
        if (actions.isEmpty()) md.append("В доступной истории Zabbix нет записей о действиях.\n");
        actions.forEach(row -> md.append(row.line()).append('\n'));
        if (!advisorComments.isEmpty()) {
            md.append("\n## Автокомментарии Advisor\n\n");
            advisorComments.forEach((comment, n) -> md.append(n).append(". ").append(comment).append('\n'));
        }
        return md.toString();
    }

    private static String number(double value) {
        if (!Double.isFinite(value)) return "нет данных";
        return BigDecimal.valueOf(value).round(METRIC_PRECISION).stripTrailingZeros().toPlainString();
    }

    private static String hypothesis(Suspect top) {
        var h = top.hypothesis();
        if (h == null) return "Гипотеза Advisor · источник на сервисе " + text(top.host()) + ".";
        return switch (h.location()) {
            case SERVICE -> "Гипотеза Advisor · источник на сервисе " + text(h.target()) + ".";
            case PATH -> "Гипотеза Advisor · сбой на пути " + text(top.host()) + " → " + text(h.target()) + ".";
            case INSUFFICIENT_DATA -> "Причина не установлена. Недостаточно данных по " + text(top.host()) + ".";
        };
    }

    /** Поля Zabbix и текст инженера должны остаться текстом внутри одной строки Markdown. */
    private static String text(String value) {
        if (value == null) return "";
        return MARKUP.matcher(WHITESPACE.matcher(value).replaceAll(" ").strip()).replaceAll("\\\\$1");
    }
}
