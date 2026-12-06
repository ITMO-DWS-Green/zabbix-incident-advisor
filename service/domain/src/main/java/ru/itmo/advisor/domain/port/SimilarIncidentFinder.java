package ru.itmo.advisor.domain.port;

import java.util.List;
import java.util.UUID;

/** Ищет завершённые до текущего эпизода разборы по источнику, отклонениям метрик и шаблонам логов. */
public interface SimilarIncidentFinder {
    record Match(UUID incidentId, boolean sameSource, int commonMetrics, int commonLogPatterns) { }

    List<Match> findPrevious(UUID incidentId, int limit);
}
