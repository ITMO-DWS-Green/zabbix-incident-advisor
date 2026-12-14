package ru.itmo.advisor.analysis.explain;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.context;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import ru.itmo.advisor.domain.fixtures.CascadeFixture;
import ru.itmo.advisor.domain.model.EpisodeAnalysis;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.LogEvidence;
import ru.itmo.advisor.domain.model.MetricDeviation;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.port.LlmClient;

class TemplateExplanationWriterTest {

    private static final String TRIGGER = "gateway: доля 5xx выше 10%";
    private static final String REASON = "У orders ошибки при вызове database";
    private static final String LOG_LINE = "Unhandled exception: Deadlock detected";

    private final IncidentContext cascade = context(incident(1, "gateway", TRIGGER, START), WINDOW,
            CascadeFixture.GRAPH, List.of("gateway", "orders", "database"), List.of(), List.of());
    private final List<Suspect> suspects = List.of(new Suspect("database", 1, CascadeFixture.FAULT_START,
            List.of(REASON)));
    private final List<MetricDeviation> deviations = List.of(new MetricDeviation("database", "database-1",
            "Средняя задержка", "ms", 50, 4000, CascadeFixture.FAULT_START, 20));
    private final List<LogEvidence> logs = List.of(new LogEvidence("database", "database-log", "Deadlock detected",
            LOG_LINE, 3, CascadeFixture.FAULT_START, true));

    @Test
    void templateExplainsCascadeWithMetricAndLogEvidence() {
        Explanation explanation = template().write(cascade, suspects, deviations, logs);

        assertThat(explanation.generatedBy()).isEqualTo("template");
        assertThat(explanation.summary()).contains("Вероятный источник — database", REASON);
        assertThat(explanation.details()).contains(TRIGGER, "gateway, orders, database", REASON,
                "database / Средняя задержка", "обычно 50.0, стало 4000.0", CascadeFixture.FAULT_START.toString(),
                "database: " + LOG_LINE + " (3 раз)");
    }

    @Test
    void templateReportsMissingEvidenceWithoutNamingASource() {
        Explanation explanation = template().write(cascade, List.of(), List.of(), List.of());

        assertThat(explanation.generatedBy()).isEqualTo("template");
        assertThat(explanation.summary()).isEqualTo("Недостаточно данных для определения источника.");
        assertThat(explanation.details()).contains(TRIGGER).doesNotContain("Логи:");
    }

    @Test
    void fallsBackToSameTemplateWhenLlmNamesServiceOutsideFacts() {
        assertFallsBack(request -> new LlmClient.Response("Вероятный источник — unknown-worker.", "fake-llm", 1));
    }

    @Test
    void fallsBackWhenLlmThrows() {
        assertFallsBack(request -> {
            throw new IllegalStateException("LLM недоступна");
        });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" \t\n", "4", "2: задержка 9000 ms"})
    void fallsBackWhenLlmDoesNotReturnAnOfferedNumber(String text) {
        assertFallsBack(request -> new LlmClient.Response(text, "fake-llm", 1));
    }

    @Test
    void usesSelectedEvidenceAndKeepsDetailsFromFacts() {
        var episode = new EpisodeAnalysis(2, List.of(1L), WINDOW, WINDOW, WINDOW, List.of(), List.of());
        var revised = new IncidentContext(cascade.incident(), cascade.window(), cascade.graph(), List.of("gateway", "orders"),
                cascade.metrics(), cascade.logs(), episode);
        List<LlmClient.Request> requests = new ArrayList<>();
        var writer = writer(true, request -> {
            requests.add(request);
            return new LlmClient.Response(" 2\n", "fake-llm", 1);
        });

        Explanation explanation = writer.write(revised, suspects, deviations, logs);

        assertThat(explanation.generatedBy()).isEqualTo("fake-llm");
        assertThat(explanation.summary()).isEqualTo(
                "Вероятный источник — database. Метрика «Средняя задержка»: обычно 50.0 ms, стало 4000.0 ms. Версия 2.");
        assertThat(explanation.details()).isEqualTo(template().write(revised, suspects, deviations, logs).details())
                .contains(TRIGGER, LOG_LINE, "Версия 2, события Zabbix [1]");
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.sensitive()).containsExactlyInAnyOrder("gateway", "orders", "database");
            assertThat(request.messages().getLast().content())
                    .contains("1) " + REASON, "2) Метрика «Средняя задержка»", "3) Число строк", "Deadlock detected")
                    .doesNotContain(LOG_LINE);
        });
    }

    @Test
    void skipsLlmWhenThereIsNoSingleSourceOrNoEvidenceForIt() {
        var writer = writer(true, request -> {
            throw new AssertionError("Для этого разбора достаточно шаблона");
        });
        var alternative = new Suspect("orders", 0.95, CascadeFixture.FAULT_START, List.of(REASON));
        var unsupported = new Suspect("database", 0.1, CascadeFixture.FAULT_START, List.of(REASON));
        var noEvidence = new Suspect("database", 1, CascadeFixture.FAULT_START, List.of());

        assertThat(writer.write(cascade, List.of(suspects.getFirst(), alternative), deviations, logs).summary())
                .contains("Несколько версий источника");
        assertThat(writer.write(cascade, List.of(unsupported), deviations, logs).summary())
                .contains("недостаточно данных");
        assertThat(writer.write(cascade, List.of(noEvidence), List.of(), List.of()).generatedBy()).isEqualTo("template");
    }

    private void assertFallsBack(Function<LlmClient.Request, LlmClient.Response> responder) {
        Explanation expected = template().write(cascade, suspects, deviations, logs);
        List<LlmClient.Request> requests = new ArrayList<>();
        var writer = writer(true, request -> {
            requests.add(request);
            return responder.apply(request);
        });

        assertThat(writer.write(cascade, suspects, deviations, logs)).isEqualTo(expected);
        assertThat(requests).hasSize(1);
    }

    private static TemplateExplanationWriter template() {
        return writer(false, request -> {
            throw new AssertionError("При отключённой LLM используется шаблон");
        });
    }

    private static TemplateExplanationWriter writer(boolean enabled, Function<LlmClient.Request, LlmClient.Response> responder) {
        return new TemplateExplanationWriter(new LlmClient() {
            @Override
            public Response complete(Request request) {
                return responder.apply(request);
            }

            @Override
            public boolean enabled() {
                return enabled;
            }
        });
    }
}
