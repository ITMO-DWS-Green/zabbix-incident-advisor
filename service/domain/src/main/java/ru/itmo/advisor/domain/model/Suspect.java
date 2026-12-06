package ru.itmo.advisor.domain.model;

import java.time.Instant;
import java.util.List;

/**
 * Сервис, который может быть первопричиной. Список подозреваемых отсортирован: первый — самый вероятный.
 *
 * @param reasons почему он под подозрением — короткие фразы для объяснения
 */
public record Suspect(String host, double score, Instant firstDeviationAt, List<String> reasons,
                      Hypothesis hypothesis) {

    public enum Location { SERVICE, PATH, INSUFFICIENT_DATA }
    public enum Telemetry { NO_DATA, OBSERVED, DIRECT_SIGNAL }
    public record Hypothesis(Location location, String target, Telemetry telemetry, List<String> alternatives) { }

    public Suspect(String host, double score, Instant firstDeviationAt, List<String> reasons) {
        this(host, score, firstDeviationAt, reasons, null);
    }

    /** Имя сервиса для оценки. Гипотеза о пути или недостатке данных не локализует сервис. */
    public String serviceSource() {
        return hypothesis == null || hypothesis.location() == Location.SERVICE ? host : null;
    }

    public Suspect {
        reasons = reasons == null ? List.of() : List.copyOf(reasons);
    }
}
