package ru.itmo.advisor.analysis.ranking;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;
import ru.itmo.advisor.domain.model.ProblemSignal;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.IncidentMergePolicy;

/**
 * Точное совпадение сигнала имеет приоритет. Затем выбирается совпадение по смыслу, затем по графу.
 * <ol>
 *   <li><b>Один симптом.</b> Одновременные проблемы одного хоста в пределах окна имеют похожие
 *       векторы названий и тегов.</li>
 *   <li><b>Каскад.</b> Началась не дальше {@code window} от начала инцидента (в любую сторону: события приходят
 *       не по порядку), и её хост связан с хостом активной проблемы цепочкой зависимостей
 *       по карте связей — в любую сторону: сбой зависимости поднимается к зависимым.</li>
 *   <li><b>Поздняя причина.</b> Началась позже окна, но не дальше {@code 2 × window}, на сервисе, от которого
 *       зависят хосты ещё открытых проблем инцидента. Так бывает, когда источник упал:
 *       зависимые сразу ловят 5xx, а у него самого срабатывает только «нет данных» — через минуту.</li>
 * </ol>
 * Повторное наблюдение того же незакрытого сигнала продлевает эпизод и после окна.
 * Если остаются равноправные кандидаты, проблема получает собственный ID. Окно отсчитывается от начала инцидента, а не от последней
 * проблемы: иначе каскад «съест» и независимый сбой, начавшийся позже. Поздний сбой на <i>зависимом</i>
 * сервисе (gateway после database в {@code two-incidents}) — отдельный инцидент, даже если у него уже
 * есть каскадная проблема этого инцидента. Окно {@code 0} выключает
 * объединение.
 *
 * <p>Сервисы, которые просто зависят от одного и того же (соседи по общей зависимости), сами по себе
 * не связаны: их объединяет проблема на общей зависимости, если она есть.
 */
public class GraphWindowMergePolicy implements IncidentMergePolicy {

    private static final LocalProblemEmbeddings EMBEDDINGS = new LocalProblemEmbeddings();
    private final Duration window;

    public GraphWindowMergePolicy(Duration window) {
        this.window = window;
    }

    @Override
    public Duration window() {
        return window;
    }

    @Override
    public Optional<Incident> mergeInto(Problem problem, List<Incident> open, ServiceGraph graph) {
        if (window.isZero() || window.isNegative()) {
            return Optional.empty();
        }
        List<Incident> possible = open.stream()
                .filter(i -> i.resolvedAt() == null || i.resolvedAt().isAfter(problem.startedAt()))
                .filter(i -> problem.isOpen() || problem.resolvedAt().isAfter(i.startedAt()))
                .filter(i -> {
                    var same = i.problems().stream().filter(problem::sameSignal).toList();
                    return same.isEmpty() || same.stream().anyMatch(p -> overlap(p, problem));
                })
                .toList();
        List<Incident> matches = possible.stream()
                .filter(i -> i.problems().stream().anyMatch(problem::sameSignal)).toList();
        if (!matches.isEmpty()) return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
        possible = possible.stream().filter(i -> i.problems().stream()
                .noneMatch(p -> independentLocalSignals(problem, p, graph))).toList();
        if (!possible.isEmpty()) {
            double[] embedding = EMBEDDINGS.embed(problem);
            if (embedding.length > 0) {
                matches = possible.stream().filter(i -> sameSymptom(problem, embedding, i)).toList();
            }
        }
        if (matches.isEmpty()) {
            matches = possible.stream().filter(i -> withinWindow(i.startedAt(), problem.startedAt())
                    && i.problems().stream().anyMatch(p -> sameLocalEpisode(p, problem))).toList();
        }
        if (matches.isEmpty()) {
            matches = possible.stream().filter(i -> cascade(problem, i, graph) || lateCause(problem, i, graph)).toList();
        }
        return matches.size() == 1 ? Optional.of(matches.getFirst()) : Optional.empty();
    }

    private boolean sameLocalEpisode(Problem a, Problem b) {
        if (!overlap(a, b) || !withinWindow(a.startedAt(), b.startedAt())
                || a.hostNames().stream().noneMatch(b.hostNames()::contains)) return false;
        var left = ProblemSignal.of(a);
        var right = ProblemSignal.of(b);
        if (indicator(a)) return right != ProblemSignal.OTHER || indicator(b);
        if (indicator(b)) return left != ProblemSignal.OTHER;
        return (left == ProblemSignal.DOWN && outageSymptom(right))
                || (right == ProblemSignal.DOWN && outageSymptom(left));
    }

    /** These derived triggers summarize measurements already collected for the same host. */
    private static boolean indicator(Problem p) {
        return p.tag("advisor.signal").map(t -> "anomaly".equals(t.value())).orElse(false)
                || p.tag("metric").map(t -> "advisor.log.new_signatures_5m".equals(t.value())).orElse(false)
                || p.triggerName().endsWith(": аномальное сочетание метрик")
                || p.triggerName().endsWith(": новые типы ошибок в логах");
    }

    /** A caller's 4xx does not explain a dependency's 5xx. Retained heap on another host is also local evidence. */
    private static boolean independentLocalSignals(Problem a, Problem b, ServiceGraph graph) {
        if (!overlap(a, b)) return false;
        var left = ProblemSignal.of(a);
        var right = ProblemSignal.of(b);
        if (left == ProblemSignal.HEAP_GROWTH || right == ProblemSignal.HEAP_GROWTH) {
            var other = left == ProblemSignal.HEAP_GROWTH ? right : left;
            return (other == ProblemSignal.HEAP_GROWTH || other == ProblemSignal.CLIENT_ERRORS)
                    && Collections.disjoint(a.hostNames(), b.hostNames());
        }
        if (left == ProblemSignal.CLIENT_ERRORS && right == ProblemSignal.SERVER_ERRORS)
            return callerRejectsRequests(a, b, graph);
        if (right == ProblemSignal.CLIENT_ERRORS && left == ProblemSignal.SERVER_ERRORS)
            return callerRejectsRequests(b, a, graph);
        return false;
    }

    private static boolean callerRejectsRequests(Problem client, Problem server, ServiceGraph graph) {
        for (String from : client.hostNames()) {
            for (String to : server.hostNames()) {
                if (!from.equals(to) && dependsOn(graph, from, to) && !dependsOn(graph, to, from)) return true;
            }
        }
        return false;
    }

    private static boolean outageSymptom(ProblemSignal signal) {
        return signal == ProblemSignal.SERVER_ERRORS || signal == ProblemSignal.LATENCY;
    }

    private static boolean overlap(Problem a, Problem b) {
        return (a.isOpen() || a.resolvedAt().isAfter(b.startedAt()))
                && (b.isOpen() || b.resolvedAt().isAfter(a.startedAt()));
    }

    private boolean sameSymptom(Problem problem, double[] embedding, Incident incident) {
        if (!withinWindow(incident.startedAt(), problem.startedAt())) return false;
        var hosts = problem.hostNames();
        return incident.problems().stream().anyMatch(previous -> overlap(problem, previous)
                && withinWindow(previous.startedAt(), problem.startedAt())
                && previous.hostNames().stream().anyMatch(h -> h != null && !h.isBlank() && hosts.contains(h))
                && LocalProblemEmbeddings.similar(embedding, EMBEDDINGS.embed(previous)));
    }

    private boolean withinWindow(Instant a, Instant b) {
        return Duration.between(a, b).abs().compareTo(window) <= 0;
    }

    private boolean cascade(Problem problem, Incident incident, ServiceGraph graph) {
        if (!withinWindow(incident.startedAt(), problem.startedAt())) {
            return false;
        }
        for (Problem previous : incident.problems()) {
            if (overlap(problem, previous)) {
                for (String a : problem.hostNames()) {
                    for (String b : previous.hostNames()) {
                        if (!a.equals(b) && (dependsOn(graph, a, b) || dependsOn(graph, b, a))) return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean lateCause(Problem problem, Incident incident, ServiceGraph graph) {
        Duration since = Duration.between(incident.startedAt(), problem.startedAt());
        if (since.compareTo(window) <= 0 || since.compareTo(window.multipliedBy(2)) > 0) {
            return false;
        }
        for (Problem symptom : incident.problems()) {
            if (!overlap(symptom, problem)) {
                continue;
            }
            for (String affected : symptom.hostNames()) {
                for (String cause : problem.hostNames()) {
                    if (!affected.equals(cause) && dependsOn(graph, affected, cause)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** {@code from} зависит от {@code to} напрямую или через других. */
    private static boolean dependsOn(ServiceGraph graph, String from, String to) {
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(graph.dependencies(from));
        while (!queue.isEmpty()) {
            String next = queue.poll();
            if (next.equals(to)) {
                return true;
            }
            if (seen.add(next)) {
                queue.addAll(graph.dependencies(next));
            }
        }
        return false;
    }
}
