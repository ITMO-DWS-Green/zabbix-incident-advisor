package ru.itmo.advisor.analysis.graph;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;

/**
 * Идея 6, дополнение к {@link TagServiceGraphProvider}: связи, которых нет в тегах {@code depends_on},
 * восстанавливаются из логов (#14). Если в строке лога хоста {@code A} встречается имя хоста {@code B}
 * рядом с признаком отказа связи (connection refused, timeout, unreachable…), значит {@code A} вызывает
 * {@code B} — появляется ребро «A → B».
 *
 * <p>Ложные рёбра отсекаются двумя правилами:
 * <ol>
 *   <li>упоминание имени считается только вместе с сигналом зависимости — строка
 *       «Order read ok» не породит ребро к хосту {@code orders};</li>
 *   <li>неоднозначные имена хостов (общие слова) игнорируются: лучше не дать ребро,
 *       чем дать ложное (честная неопределённость).</li>
 * </ol>
 *
 * <p>Направление ребра задаётся владельцем лога: лог принадлежит вызывающему, имя в нём — вызываемому.
 */
public class LogServiceGraphProvider implements ServiceGraphProvider {

    /** Имена, слишком общие, чтобы по одному слову привязывать ребро к конкретному хосту. */
    static final Set<String> AMBIGUOUS_NAMES = Set.of(
            "app", "web", "host", "server", "service", "system", "client", "node", "api",
            "user", "request", "response", "error", "test", "main", "core", "data", "db",
            "proxy", "auth", "cache", "queue", "worker", "job", "log", "logs", "frontend", "backend");

    /** Признак того, что строка — попытка достучаться до зависимости, а не просто её упоминание. */
    static final Pattern DEPENDENCY_SIGNAL = Pattern.compile(
            "(?i)(connection refused|connection reset|connection timed? ?out|connect timed? ?out|"
                    + "timed? ?out|timeout|time[- ]?out|failed to connect|unable to connect|"
                    + "could not connect|cannot connect|unreachable|no route to host|upstream|downstream)");

    private final ServiceGraphProvider tags;

    public LogServiceGraphProvider(ServiceGraphProvider tags) {
        this.tags = tags;
    }

    @Override
    public ServiceGraph build(List<HostInfo> hosts) {
        return tags.build(hosts);
    }

    @Override
    public ServiceGraph build(List<HostInfo> hosts, List<LogSeries> logs) {
        ServiceGraph base = tags.build(hosts);
        Map<String, Set<String>> edges = new LinkedHashMap<>();
        base.dependsOn().forEach((from, deps) -> edges.put(from, new LinkedHashSet<>(deps)));
        for (HostInfo host : hosts) {
            edges.putIfAbsent(host.host(), new LinkedHashSet<>());
        }

        // Имена хостов известны до цикла по логам — компилируем по одному паттерну на хост,
        // а не на каждую пару (строка лога × имя хоста).
        Map<String, Pattern> namePatterns = new LinkedHashMap<>();
        for (HostInfo host : hosts) {
            if (!isAmbiguous(host.host())) {
                namePatterns.put(host.host(), hostPattern(host.host()));
            }
        }

        for (LogSeries series : logs) {
            String from = series.item().host();
            for (LogSeries.Line line : series.lines()) {
                String text = line.text() == null ? "" : line.text();
                if (!DEPENDENCY_SIGNAL.matcher(text).find()) {
                    continue;
                }
                for (Map.Entry<String, Pattern> name : namePatterns.entrySet()) {
                    String to = name.getKey();
                    if (to.equals(from) || !name.getValue().matcher(text).find()) {
                        continue;
                    }
                    edges.computeIfAbsent(from, k -> new LinkedHashSet<>()).add(to);
                }
            }
        }
        return new ServiceGraph(edges);
    }

    /** Общее слово — неоднозначный идентификатор хоста, по нему ребро не строим. */
    private static boolean isAmbiguous(String host) {
        return host == null || host.length() < 3
                || AMBIGUOUS_NAMES.contains(host.toLowerCase(Locale.ROOT));
    }

    /** Имя хоста как отдельное слово, без учёта регистра. */
    private static Pattern hostPattern(String host) {
        return Pattern.compile("\\b" + Pattern.quote(host) + "\\b", Pattern.CASE_INSENSITIVE);
    }
}
