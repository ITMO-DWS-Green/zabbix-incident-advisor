package ru.itmo.advisor.analysis.graph;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import ru.itmo.advisor.domain.model.GraphSnapshot;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.MetricDeviation;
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
    public ServiceGraph build(Input input) {
        return tags.build(input);
    }

    @Override
    public GraphSnapshot withMetricCandidates(ServiceGraph graph,
            List<MetricDeviation> deviations) {
        return tags.withMetricCandidates(graph, deviations);
    }

    public ServiceGraph build(List<HostInfo> hosts, List<LogSeries> logs) {
        var matcher = new Targets(hosts);
        var calls = new ArrayList<Call>();
        for (var series : logs) {
            for (var line : series.lines()) {
                String peer = matcher.peer(series.item().host(), line.text());
                if (peer != null) calls.add(new Call(series.item().host(), peer, line.time(), series.item().itemId()));
            }
        }
        Instant asOf = calls.stream().map(Call::time).max(Instant::compareTo).orElseGet(Instant::now);
        return tags.build(new Input(asOf, new Catalog(asOf, hosts), calls, List.of(), List.of()));
    }

    /** Match only a single unambiguous peer named alongside a dependency error. */
    public static final class Targets {
        private final Map<String, Pattern> names = new LinkedHashMap<>();

        public Targets(List<HostInfo> hosts) {
            for (var host : hosts) {
                if (!isAmbiguous(host.host())) names.put(host.host(), hostPattern(host.host()));
            }
        }

        public String peer(String caller, String line) {
            if (line == null || !DEPENDENCY_SIGNAL.matcher(line).find()) return null;
            String peer = null;
            for (var entry : names.entrySet()) {
                if (!entry.getKey().equals(caller) && entry.getValue().matcher(line).find()) {
                    if (peer != null) return null;
                    peer = entry.getKey();
                }
            }
            return peer;
        }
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
