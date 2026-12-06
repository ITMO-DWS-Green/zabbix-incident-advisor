package ru.itmo.advisor.app.connector;

import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.analysis.stream.LogSignatureStore;
import ru.itmo.advisor.domain.port.ZabbixWriter;

@Component
public class LogSignaturePublisher {
    static final String ITEM_KEY = "advisor.log.new_signatures_5m";
    private static final Duration WINDOW = Duration.ofMinutes(5);
    private static final Logger LOG = LoggerFactory.getLogger(LogSignaturePublisher.class);
    private final LogSignatureStore store;
    private final ZabbixWriter zabbix;
    private final Clock clock;

    public LogSignaturePublisher(LogSignatureStore store, ZabbixWriter zabbix, Clock clock) {
        this.store = store;
        this.zabbix = zabbix;
        this.clock = clock;
    }

    /** Публикует и нули: триггер должен закрыться, даже если новых строк больше нет. */
    @Scheduled(fixedDelay = 15, timeUnit = TimeUnit.SECONDS)
    public void publish() {
        var now = clock.instant();
        store.counts(now.minus(WINDOW), now).forEach((host, count) -> {
            try {
                zabbix.push(host, ITEM_KEY, count);
            } catch (RuntimeException e) {
                LOG.warn("Не удалось записать {} для {}: {}", ITEM_KEY, host, e.getMessage());
            }
        });
    }
}
