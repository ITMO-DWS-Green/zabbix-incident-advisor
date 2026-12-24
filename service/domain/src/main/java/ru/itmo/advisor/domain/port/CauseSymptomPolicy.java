package ru.itmo.advisor.domain.port;

import java.util.List;
import ru.itmo.advisor.domain.model.Incident;

/** Рекомендации для точных событий одной сохранённой версии разбора. */
public interface CauseSymptomPolicy {
    record Recommendation(long causeEventId, long symptomEventId, String reason) { }

    List<Recommendation> recommend(Incident analyzed);
}
