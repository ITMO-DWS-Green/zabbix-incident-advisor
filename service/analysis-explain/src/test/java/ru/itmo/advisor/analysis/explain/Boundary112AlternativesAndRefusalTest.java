package ru.itmo.advisor.analysis.explain;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.WINDOW;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.context;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.model.Explanation;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.port.LlmClient;

/**
 * #112 — честное отсутствие ответа и несколько равносильных гипотез. Шаблон объяснения не должен
 * выдавать уверенный источник, когда доказательств нет или кандидаты равносильны.
 */
class Boundary112AlternativesAndRefusalTest {

    private static final String TRIGGER = "gateway: доля 5xx выше 10%";
    private final IncidentContext independent = context(incident(1, "gateway", TRIGGER, START), WINDOW,
            ServiceGraph.empty(), List.of("database", "ledger"), List.of(), List.of());

    /**
     * Fallback ранкера: список не пуст, но score 0.1 и подтверждений нет. Уверенный
     * «вероятный источник» называть нельзя — это ошибочный уверенный ответ из #113.
     */
    @Test
    @Tag("mvp-target")
    void lowConfidenceFallbackDoesNotNameAConfidentSource() {
        var suspects = List.of(new Suspect("gateway", 0.1, START,
                List.of("Хост проблемы; подтверждений в метриках и логах нет")));
        Explanation explanation = template().write(independent, suspects, List.of(), List.of());

        assertThat(explanation.summary()).doesNotContain("Вероятный источник");
    }

    /** Два равносильных независимых кандидата: обе гипотезы должны быть видны, а не один ответ. */
    @Test
    @Tag("mvp-target")
    void equalAlternativesAreSurfacedAsMultipleHypotheses() {
        var suspects = List.of(
                new Suspect("database", 0.8, START, List.of("Первые признаки сбоя в своей группе")),
                new Suspect("ledger", 0.8, START, List.of("Первые признаки сбоя в своей группе")));
        Explanation explanation = template().write(independent, suspects, List.of(), List.of());

        assertThat(explanation.summary()).contains("database", "ledger");
    }

    private static TemplateExplanationWriter template() {
        return new TemplateExplanationWriter(new LlmClient() {
            @Override
            public Response complete(Request request) {
                throw new AssertionError("LLM отключена, используется шаблон");
            }

            @Override
            public boolean enabled() {
                return false;
            }
        });
    }
}
