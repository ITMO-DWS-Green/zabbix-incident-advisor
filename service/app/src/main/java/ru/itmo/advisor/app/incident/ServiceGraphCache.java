package ru.itmo.advisor.app.incident;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.domain.model.GraphSnapshot.Source;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Input;

/** Первому событию достаточно тегов. Обнаружение по логам для объединения всегда идёт в фоне. */
@Component
public class ServiceGraphCache implements DisposableBean {
    private static final Logger LOG = LoggerFactory.getLogger(ServiceGraphCache.class);
    static final Duration TTL = Duration.ofMinutes(1);

    private final ServiceGraphProvider graphs;
    private final ContextSource source;
    private final Clock clock;
    private final ExecutorService refresher = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "graph-refresh");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Cached cached;
    private record Cached(ServiceGraph graph, Instant sampledAt, Instant expiresAt, boolean discovered) { }

    public ServiceGraphCache(ServiceGraphProvider graphs, ContextSource source, Clock clock) {
        this.graphs = graphs;
        this.source = source;
        this.clock = clock;
    }

    public ServiceGraph get() {
        return available().orElseGet(ServiceGraph::empty);
    }

    /** Пустая карта из каталога и недоступный каталог дают разные результаты проверки покрытия. */
    public Optional<ServiceGraph> available() {
        Instant now = clock.instant();
        if (cached == null) {
            refresh(now, false);
        }
        Cached current = cached;
        if (current == null || !now.isBefore(current.sampledAt().plus(TTL)) || !now.isBefore(current.expiresAt())) {
            refreshInBackground();
        }
        if (current == null) {
            return Optional.empty();
        }
        if (now.isBefore(current.expiresAt())) {
            return Optional.of(current.graph());
        }
        // Пока обновление идёт, оставляем теги и ещё действующие наблюдения для объединения проблем.
        Map<String, Set<String>> fresh = new LinkedHashMap<>();
        current.graph().snapshot().edges().stream()
                .filter(e -> e.source() == Source.HOST_TAG || e.observedAt().plus(ServiceGraphProvider.OBSERVATION_TTL).isAfter(now))
                .forEach(e -> fresh.computeIfAbsent(e.caller(), k -> new LinkedHashSet<>()).add(e.target()));
        return Optional.of(new ServiceGraph(fresh));
    }

    @EventListener(ApplicationReadyEvent.class)
    public void refreshInBackground() {
        if (refreshing.compareAndSet(false, true)) {
            refresher.execute(() -> {
                try {
                    refresh(clock.instant(), true);
                } finally {
                    refreshing.set(false);
                }
            });
        }
    }

    private void refresh(Instant at, boolean discover) {
        try {
            var catalog = source.catalog(at, false);
            if (catalog.observedAt() == null) {
                return;
            }
            var input = discover ? source.discover(catalog, at, List.of())
                    : new Input(at, catalog, List.of(), List.of(), List.of());
            ServiceGraph graph = graphs.build(input);
            Instant expires = graph.snapshot().edges().stream().filter(e -> e.source() != Source.HOST_TAG)
                    .map(e -> e.observedAt().plus(ServiceGraphProvider.OBSERVATION_TTL))
                    .min(Instant::compareTo).orElse(Instant.MAX);
            publish(new Cached(graph, at, expires, discover));
        } catch (RuntimeException e) {
            LOG.warn("Карта связей не построена: {}", e.getMessage());
        }
    }

    private synchronized void publish(Cached next) {
        if (cached == null || next.sampledAt().isAfter(cached.sampledAt())
                || (next.sampledAt().equals(cached.sampledAt()) && next.discovered())) {
            cached = next;
        }
    }

    @Override
    public void destroy() {
        refresher.shutdownNow();
    }
}
