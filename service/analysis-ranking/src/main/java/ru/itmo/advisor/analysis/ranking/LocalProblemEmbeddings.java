package ru.itmo.advisor.analysis.ranking;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.Tag;

/** Локальная модель: координата вектора — сходство текста с примерами одного симптома на русском и английском. */
final class LocalProblemEmbeddings {
    private static final List<List<String>> EXAMPLES = List.of(
            List.of("недоступен", "недоступна", "недоступно", "нет ответа", "не отвечает", "перестал отвечать",
                    "нет связи", "истекло время ожидания", "таймаут", "тайм-аут", "unavailable", "unreachable",
                    "not available", "no response", "not responding", "does not respond", "timed out", "timeout"),
            List.of("высокая задержка", "медленный ответ", "долгое время ответа", "отвечает медленно",
                    "растёт время отклика", "high latency", "slow response", "response time too high"),
            List.of("мало места на диске", "закончилось место", "диск заполнен", "файловая система переполнена",
                    "disk full", "low disk space", "filesystem is running out of space"),
            List.of("не хватает памяти", "память исчерпана", "мало свободной памяти", "out of memory",
                    "low available memory", "memory exhausted"),
            List.of("процессор перегружен", "высокая загрузка процессора", "high cpu utilization", "cpu overloaded"),
            List.of("доля 5xx", "ошибки 5xx", "внутренняя ошибка сервера", "http 500", "internal server error"),
            List.of("доля 4xx", "ошибки 4xx", "ошибки клиентских запросов", "http client errors"));

    // Служебные теги описывают размещение, маршрутизацию и идентификаторы событий.
    private static final Set<String> METADATA = Set.of("host", "hostname", "service", "team", "depends_on",
            "env", "environment", "stand", "site", "region", "severity", "priority", "itemid", "triggerid");
    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final double MIN_EXAMPLE_COSINE = 0.70;
    private static final double MIN_EXAMPLE_COVERAGE = 0.70;
    private static final double MIN_PROBLEM_COSINE = 0.90;

    private final Map<String, Double> idf = new HashMap<>();
    private final List<List<Map<String, Double>>> examples = new ArrayList<>();

    LocalProblemEmbeddings() {
        var documents = EXAMPLES.stream().map(group -> group.stream().map(LocalProblemEmbeddings::terms).toList())
                .toList();
        int documentCount = EXAMPLES.stream().mapToInt(List::size).sum();
        for (var group : documents) {
            for (var document : group) {
                document.forEach(term -> idf.merge(term, 1.0, Double::sum));
            }
        }
        idf.replaceAll((term, frequency) -> 1 + Math.log((documentCount + 1) / (frequency + 1)));
        for (var group : documents) {
            examples.add(group.stream().map(this::unitVector).toList());
        }
    }

    /** Нормированный вектор названия и описательных тегов. Пустой вектор означает нехватку признаков. */
    double[] embed(Problem problem) {
        String title = problem.triggerName();
        int colon = title.indexOf(':');
        if (colon >= 0) {
            String prefix = title.substring(0, colon).strip();
            if (problem.hosts().stream().anyMatch(h ->
                    prefix.equalsIgnoreCase(h.host()) || prefix.equalsIgnoreCase(h.name()))) {
                title = title.substring(colon + 1);
            }
        }
        double[] name = project(title);
        double[] tags = new double[examples.size()];
        for (Tag tag : problem.tags()) {
            if (tag.tag() == null || tag.value() == null
                    || METADATA.contains(tag.tag().strip().toLowerCase(Locale.ROOT))) {
                continue;
            }
            double[] value = project(tag.value());
            for (int i = 0; i < tags.length; i++) {
                tags[i] = Math.max(tags[i], value[i]);
            }
        }
        for (int i = 0; i < name.length; i++) {
            name[i] = 2 * name[i] + tags[i];
        }
        double norm = Math.sqrt(Arrays.stream(name).map(v -> v * v).sum());
        if (norm == 0) return new double[0];
        for (int i = 0; i < name.length; i++) name[i] /= norm;
        return name;
    }

    static boolean similar(double[] a, double[] b) {
        if (a.length == 0 || b.length == 0) return false;
        double cosine = 0;
        for (int i = 0; i < a.length; i++) cosine += a[i] * b[i];
        return cosine >= MIN_PROBLEM_COSINE;
    }

    private double[] project(String text) {
        var input = unitVector(terms(text));
        double[] result = new double[examples.size()];
        if (input.isEmpty()) return result;
        for (int i = 0; i < examples.size(); i++) {
            result[i] = examples.get(i).stream().mapToDouble(example -> exampleScore(input, example)).max().orElse(0);
        }
        return result;
    }

    private static double exampleScore(Map<String, Double> input, Map<String, Double> example) {
        double cosine = 0;
        double coverage = 0;
        for (var term : example.entrySet()) {
            Double observed = input.get(term.getKey());
            if (observed != null) {
                double weight = term.getValue();
                cosine += weight * observed;
                coverage += weight * weight;
            }
        }
        // Общей части «высокая загрузка» мало для примера «высокая загрузка процессора».
        return cosine >= MIN_EXAMPLE_COSINE && coverage >= MIN_EXAMPLE_COVERAGE ? cosine : 0;
    }

    /** Бинарный TF-IDF слов и соседних пар слов. Порядок различает, например, «нет ответа» и «время ответа». */
    private Map<String, Double> unitVector(Set<String> terms) {
        Map<String, Double> vector = new HashMap<>();
        for (String term : terms) {
            Double weight = idf.get(term);
            if (weight != null) vector.put(term, weight);
        }
        double norm = Math.sqrt(vector.values().stream().mapToDouble(v -> v * v).sum());
        vector.replaceAll((term, weight) -> weight / norm);
        return vector;
    }

    private static Set<String> terms(String text) {
        var words = WORD.matcher(text.toLowerCase(Locale.ROOT).replace('ё', 'е'));
        Set<String> result = new HashSet<>();
        String previous = null;
        while (words.find()) {
            String word = words.group();
            result.add(word);
            if (previous != null) result.add(previous + " " + word);
            previous = word;
        }
        return result;
    }
}
