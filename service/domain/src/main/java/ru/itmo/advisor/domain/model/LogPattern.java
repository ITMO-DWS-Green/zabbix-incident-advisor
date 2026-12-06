package ru.itmo.advisor.domain.model;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Один и тот же шаблон для истории инцидента и потока логов Zabbix. */
public record LogPattern(Level level, String pattern) {
    public enum Level {
        NOISE, UNKNOWN, WARN, ERROR, CRITICAL;

        public boolean isError() {
            return this == ERROR || this == CRITICAL;
        }
    }

    /** Уровень стоит в начале строки, после даты; дальше по тексту те же слова — уже часть сообщения. */
    private static final int LEVEL_SEARCH_LIMIT = 80;

    private static final Pattern LEVEL =
            Pattern.compile("\\b(TRACE|DEBUG|INFO|WARN|WARNING|ERROR|FATAL|CRITICAL|SEVERE)\\b");
    // Перед объявленным уровнем допустимы дата, время и поля в квадратных скобках.
    private static final Pattern HEADER_PREFIX = Pattern.compile("(?:[\\d\\sTZ:+.,/-]|\\[[^\\]]*\\])*\\[?");
    /** Между префиксом (логгер, поток) и сообщением: {@code logger - msg} или {@code logger : msg}. */
    private static final Pattern MESSAGE_START = Pattern.compile(" [-:] ");

    private static final List<Replacement> PLACEHOLDERS = List.of(
            new Replacement("\\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\b", "<UUID>"),
            new Replacement("\\b\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?(?:Z|[+-]\\d{2}:?\\d{2})?", "<TIME>"),
            new Replacement("\\b\\d{2}:\\d{2}:\\d{2}(?:[.,]\\d+)?\\b", "<TIME>"),
            new Replacement("\\b\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d+)?\\b", "<IP>"),
            new Replacement("\\b0x[0-9a-fA-F]+\\b|\\b(?=[0-9a-f]*\\d)[0-9a-f]{12,}\\b", "<HEX>"),
            // Не после буквы: «150ms» → «<N>ms», но «oauth2» остаётся как есть.
            new Replacement("(?<![A-Za-z_])\\d+(?:\\.\\d+)?", "<N>"));

    /** Уровень и шаблон строки без префикса (время, уровень, сервис, trace id). */
    public static LogPattern parse(String text) {
        String line = text == null ? "" : text.strip();
        Matcher level = findLevelIn(line);
        if (!level.find()) {
            return new LogPattern(Level.UNKNOWN, normalize(line));
        }
        return new LogPattern(level(level.group(1)), templateAfterLevel(line, level.end()));
    }

    /** У eventlog[] Zabbix передаёт 4 для Error и 9 для Critical. В log[] уровень записан в строке. */
    public static String errorTemplate(String text, int severity) {
        if (severity != 0 && severity != 4 && severity != 9) return null;
        String line = text.strip();
        Matcher level = findLevelIn(line);
        if (level.find() && HEADER_PREFIX.matcher(line).region(0, level.start()).matches()) {
            return severity != 0 || level(level.group(1)).isError() ? templateAfterLevel(line, level.end()) : null;
        }
        return severity != 0 ? normalize(line) : null;
    }

    private static Matcher findLevelIn(String line) {
        return LEVEL.matcher(line).region(0, Math.min(line.length(), LEVEL_SEARCH_LIMIT));
    }

    private static String templateAfterLevel(String line, int end) {
        Matcher start = MESSAGE_START.matcher(line);
        return normalize(line.substring(start.find(end) ? start.end() : end));
    }

    public static String normalize(String message) {
        String result = message.strip();
        for (Replacement r : PLACEHOLDERS) {
            result = r.pattern.matcher(result).replaceAll(r.placeholder);
        }
        return result;
    }

    private static Level level(String level) {
        return switch (level) {
            case "TRACE", "DEBUG", "INFO" -> Level.NOISE;
            case "WARN", "WARNING" -> Level.WARN;
            case "FATAL", "CRITICAL" -> Level.CRITICAL;
            default -> Level.ERROR;
        };
    }

    private record Replacement(Pattern pattern, String placeholder) {
        Replacement(String regex, String placeholder) {
            this(Pattern.compile(regex), placeholder);
        }
    }
}
