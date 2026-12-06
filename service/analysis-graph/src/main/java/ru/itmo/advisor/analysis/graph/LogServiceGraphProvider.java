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
 * восстанавливаются из логов (#14). Ошибка исходящего соединения из {@code A} с явно указанным
 * адресатом {@code B} даёт ребро «A → B».
 *
 * <p>Ложные рёбра отсекаются двумя правилами:
 * <ol>
 *   <li>имя берётся из адреса назначения — путь входящего запроса и имя клиента ребра не дают;</li>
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

    private static final Pattern FAILED_CONNECTION = Pattern.compile(
            "\\b(?:(?:failed to|unable to|could not|cannot) connect to"
                    + "|connection (?:refused|reset|timed out|timeout) to|no route to host)\\s+"
                    + "(?:[a-z][a-z0-9+.-]*://)?([a-z0-9_][a-z0-9_-]*(?:\\.[a-z0-9_][a-z0-9_-]*)*)"
                    + "(?=[:/\\s,;)\\]]|\\.(?:\\s|$)|$)", Pattern.CASE_INSENSITIVE);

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

    /** Извлекает единственного адресата из сообщений об ошибках исходящего соединения. */
    public static final class Targets {
        private final Map<String, String> names = new LinkedHashMap<>();

        public Targets(List<HostInfo> hosts) {
            for (var host : hosts) {
                String name = host.host();
                if (!isAmbiguous(name)) {
                    names.merge(name.toLowerCase(Locale.ROOT), name, (a, b) -> a.equals(b) ? a : "");
                }
            }
        }

        public String peer(String caller, String line) {
            if (line == null) return null;
            var matches = FAILED_CONNECTION.matcher(line);
            String peer = null;
            while (matches.find()) {
                String target = names.get(matches.group(1).toLowerCase(Locale.ROOT));
                if (target == null || target.isEmpty() || target.equalsIgnoreCase(caller)) continue;
                if (peer != null && !peer.equals(target)) return null;
                peer = target;
            }
            return peer;
        }
    }

    /** Общее слово — неоднозначный идентификатор хоста, по нему ребро не строим. */
    private static boolean isAmbiguous(String host) {
        return host == null || host.length() < 3
                || AMBIGUOUS_NAMES.contains(host.toLowerCase(Locale.ROOT));
    }

}
