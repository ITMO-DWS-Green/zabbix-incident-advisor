package ru.itmo.advisor.app.incident;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

/** Окно UTC для одного сигнала; null в weekday означает ежедневный повтор. */
public record ExpectedWindow(String host, String triggerName, int severity, DayOfWeek weekday,
                             LocalTime startUtc, int durationMinutes) {

    public UUID id() {
        // NUL не встречается в полях PostgreSQL text. Изменение границ требует нового подтверждения.
        String identity = String.join("\0", host, triggerName, String.valueOf(severity), String.valueOf(weekday),
                startUtc.toString(), String.valueOf(durationMinutes));
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    public Optional<Instant> endContaining(Instant at) {
        var utc = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        var start = utc.toLocalDate().atTime(startUtc);
        if (utc.isBefore(start)) start = start.minusDays(1);
        if (weekday != null && start.getDayOfWeek() != weekday) return Optional.empty();
        return Optional.of(start.plusMinutes(durationMinutes).toInstant(ZoneOffset.UTC)).filter(at::isBefore);
    }
}
