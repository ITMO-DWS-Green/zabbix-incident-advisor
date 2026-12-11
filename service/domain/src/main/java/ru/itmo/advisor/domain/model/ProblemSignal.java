package ru.itmo.advisor.domain.model;

import java.util.Locale;

/** Trigger type supplied by the installation. Legacy defaults recognise the shipped trigger descriptions. */
public enum ProblemSignal {
    DOWN, NO_DATA, SERVER_ERRORS, CLIENT_ERRORS, LATENCY, HEAP_GROWTH, OTHER;

    public static ProblemSignal of(Problem problem) {
        var tag = problem.tag("advisor.signal");
        if (tag.isPresent()) {
            return switch (tag.get().value()) {
                case "down" -> DOWN;
                case "no_data" -> NO_DATA;
                case "server_errors" -> SERVER_ERRORS;
                case "client_errors" -> CLIENT_ERRORS;
                case "latency" -> LATENCY;
                case "heap_growth" -> HEAP_GROWTH;
                default -> OTHER;
            };
        }
        String name = problem.triggerName().toLowerCase(Locale.ROOT);
        if (name.endsWith("сервис недоступен")) return DOWN;
        if (name.endsWith("нет ответа больше минуты")) return NO_DATA;
        if (name.contains("доля 5xx выше")) return SERVER_ERRORS;
        if (name.contains("доля 4xx выше")) return CLIENT_ERRORS;
        if (name.contains("задержка выше")) return LATENCY;
        return OTHER;
    }
}
