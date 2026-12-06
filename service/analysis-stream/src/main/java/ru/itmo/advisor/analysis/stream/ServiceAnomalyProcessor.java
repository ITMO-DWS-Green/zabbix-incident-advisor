package ru.itmo.advisor.analysis.stream;

import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.Tag;
import ru.itmo.advisor.domain.port.ValueStreamProcessor;

/** Builds five-second host vectors in event time. The publisher runs outside the connector thread. */
public final class ServiceAnomalyProcessor implements ValueStreamProcessor {
    public static final String SCORE_KEY = "advisor.anomaly.score";
    private static final Tag INPUT = new Tag("advisor.model", "service");
    private static final Tag OUTPUT = new Tag("advisor.output", "anomaly");
    private static final int WINDOW = 5;
    private static final int LATENESS = 10;
    private static final int RETENTION = 600;
    private static final int MAX_HOSTS = 256;
    private static final int MAX_ITEMS = 32;

    public record Score(String host, long clock, double value) { }
    private record Sample(long clock, long ns, double value) {
        boolean after(Sample other) {
            return clock > other.clock || (clock == other.clock && ns > other.ns);
        }
    }

    private static final class Host {
        final TreeMap<Long, Map<Long, Sample>> windows = new TreeMap<>();
        ServiceMetricModel model = new ServiceMetricModel();
        long latest;
        long closed;
        Score pending;
    }

    private final Clock clock;
    private final Map<String, Host> hosts = new HashMap<>();

    public ServiceAnomalyProcessor(Clock clock) {
        this.clock = clock;
    }

    @Override
    public synchronized void onValues(List<ItemValue> values) {
        long now = clock.instant().getEpochSecond();
        for (ItemValue v : values) {
            if (v == null || !v.numeric() || v.host() == null || v.host().host() == null || v.host().host().isBlank()
                    || v.itemid() <= 0 || !v.itemTags().contains(INPUT) || v.itemTags().contains(OUTPUT)
                    || v.ns() < 0 || v.ns() >= 1_000_000_000
                    || v.clock() < now - RETENTION || v.clock() > now + LATENESS) continue;
            double number;
            try {
                number = v.asDouble();
            } catch (NumberFormatException e) {
                continue;
            }
            if (!Double.isFinite(number)) continue;
            String name = v.host().host();
            Host host = hosts.get(name);
            if (host == null) {
                if (hosts.size() >= MAX_HOSTS) throw new IllegalStateException("Service anomaly host limit reached");
                host = new Host();
                hosts.put(name, host);
            }
            long start = v.clock() - Math.floorMod(v.clock(), WINDOW);
            if (start <= host.closed) continue;
            host.latest = Math.max(host.latest, v.clock());
            host.windows.headMap(now - RETENTION).clear();
            var frame = host.windows.computeIfAbsent(start, unused -> new HashMap<>());
            var previous = frame.get(v.itemid());
            var sample = new Sample(v.clock(), v.ns(), number);
            if (previous == null ? frame.size() < MAX_ITEMS : sample.after(previous)) {
                frame.put(v.itemid(), sample);
            }
        }
    }

    /** At most one unacknowledged value per host. A failed host cannot stall delivery for another. */
    public synchronized List<Score> ready() {
        long now = clock.instant().getEpochSecond();
        hosts.values().removeIf(h -> h.latest < now - RETENTION);
        var scores = new ArrayList<Score>();
        hosts.forEach((name, host) -> {
            host.windows.headMap(now - RETENTION).clear();
            if (host.pending != null && host.pending.clock() < now - RETENTION) host.pending = null;
            while (host.pending == null && !host.windows.isEmpty()
                    && host.windows.firstKey() + WINDOW + LATENESS <= now) {
                var window = host.windows.pollFirstEntry();
                long start = window.getKey();
                if (start - host.closed > RETENTION) host.model = new ServiceMetricModel();
                host.closed = start;
                Map<Long, Double> vector = new HashMap<>();
                window.getValue().forEach((id, sample) -> vector.put(id, sample.value()));
                host.model.observe(vector).ifPresent(value ->
                        host.pending = new Score(name, start + WINDOW - 1, value));
            }
            if (host.pending != null) scores.add(host.pending);
        });
        return List.copyOf(scores);
    }

    public synchronized void acknowledge(Score score) {
        Host host = hosts.get(score.host());
        if (host != null && score.equals(host.pending)) host.pending = null;
    }
}
