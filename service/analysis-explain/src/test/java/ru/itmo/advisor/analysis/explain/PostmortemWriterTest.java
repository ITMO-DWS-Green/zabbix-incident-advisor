package ru.itmo.advisor.analysis.explain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.explain.PostmortemWriter.Activity;
import ru.itmo.advisor.analysis.explain.PostmortemWriter.ActivityType;
import ru.itmo.advisor.analysis.explain.PostmortemWriter.ProblemHistory;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.Feedback;
import ru.itmo.advisor.domain.model.HostRef;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentStatus;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Suspect;

class PostmortemWriterTest {
    private static final Instant START = Instant.parse("2026-11-15T12:00:00Z");
    private static final UUID ID = UUID.randomUUID();

    @Test
    void combinesBothProblemsWithDatedEvidenceAndAttributedActions() {
        var top = new Suspect("api", 0.4, START, List.of("Ошибки при вызове базы"),
                new Suspect.Hypothesis(Suspect.Location.PATH, "db", Suspect.Telemetry.NO_DATA, List.of()));
        var metric = new MetricDeviation("api", "10", "Ошибка", "%", 0, 20.123987654, START.minusSeconds(1), 2);
        var result = new AnalysisResult(START, List.of("private-neighbour"), List.of(top), List.of(metric), List.of(),
                new Explanation("Выдуманная причина", "Выдуманная причина", "model"));
        var late = new Activity(START.plusSeconds(5).getEpochSecond(), "Admin · комментарий",
                "Откатили настройку\n## Подмена <b>тега</b>", ActivityType.ACTION);
        var alert = new Activity(START.plusSeconds(3).getEpochSecond(), "Оповещение #81 · ошибка", null, ActivityType.NOTICE);
        var feedback = new Feedback(ID, Feedback.Verdict.WRONG, "proxy", "Проверено", "дежурный", START.plusSeconds(8));

        String md = PostmortemWriter.write(incident(result), List.of(feedback),
                List.of(new ProblemHistory(11, true, List.of(late)), new ProblemHistory(12, true, List.of(alert))));
        assertThat(md).containsSubsequence("11:59:59 · Отклонение", "12:00:00 · Начало", "#11 · Сработал триггер",
                "#12 · Сработал триггер", "#12 · Оповещение #81", "#12 · Восстановление", "#11 · Admin",
                "#11 · Восстановление", "12:00:07 · Инцидент закрыт");
        assertThat(md).contains("Гипотеза Advisor · сбой на пути api → db", "указан источник proxy",
                "наблюдалось 20.12 %", "0 ч 0 мин 7 с", "Срабатывания на хостах · api, db", "требуется оценка инженера")
                .doesNotContain("Выдуманная причина", "private-neighbour", "\n## Подмена", "<b>");
        assertThat(md.substring(md.indexOf("## Что сделали"))).contains("Откатили настройку")
                .doesNotContain("Оповещение");
    }

    @Test
    void oldOrMissingAnalysisAndIncompleteHistoryLeaveGapsVisible() {
        var prior = new AnalysisResult(START, List.of(), List.of(new Suspect("stale", 1, START, List.of())),
                List.of(), List.of(), null);
        for (var incident : List.of(incident(null), incident(prior).revised())) {
            String md = PostmortemWriter.write(incident, List.of(),
                    List.of(new ProblemHistory(11, false, List.of()), new ProblemHistory(12, true, List.of())));
            assertThat(md).contains("Актуальный разбор отсутствует", "доступна частично для проблем #11.",
                    "нет записей о действиях", "#12 · Восстановление").doesNotContain("stale");
        }
    }

    @Test
    void eachPublicationKeepsItsTimeAndEventButTheSameAdvisorTextAppearsOnlyOnce() {
        var note = "[incident-advisor] Разбор первой версии";
        var first = new Activity(START.getEpochSecond(), "Admin", note, ActivityType.ADVISOR_COMMENT);
        var copy = new Activity(START.plusSeconds(2).getEpochSecond(), "Admin", note, ActivityType.ADVISOR_COMMENT);
        var next = new Activity(START.plusSeconds(4).getEpochSecond(), "Admin",
                "[incident-advisor] Уточнённая версия", ActivityType.ADVISOR_COMMENT);
        String md = PostmortemWriter.write(incident(null), List.of(), List.of(
                new ProblemHistory(11, true, List.of(first, next)), new ProblemHistory(12, true, List.of(copy))));
        assertThat(md).contains("12:00:00 · #11 · Admin · автокомментарий №1",
                        "12:00:02 · #12 · Admin · автокомментарий №1",
                        "12:00:04 · #11 · Admin · автокомментарий №2", "нет записей о действиях")
                .containsOnlyOnce("Разбор первой версии").containsOnlyOnce("Уточнённая версия");
        assertThat(md.substring(0, md.indexOf("## Автокомментарии Advisor"))).doesNotContain("Разбор первой версии");
    }

    private Incident incident(AnalysisResult result) {
        var api = new HostRef("api", "API");
        var db = new HostRef("db", "DB");
        var first = new Problem(11, "API", 3, List.of(api), null, START.plusNanos(200), START.plusSeconds(7));
        var second = new Problem(12, "DB", 4, List.of(db), null, START.plusSeconds(2), START.plusSeconds(4));
        return new Incident(ID, 11, "API", 4, List.of(api, db), List.of(), START, START.plusSeconds(7),
                IncidentStatus.RESOLVED, AnalysisStatus.DONE, result, null, List.of(first, second));
    }
}
