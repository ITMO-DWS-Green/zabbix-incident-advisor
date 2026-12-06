package ru.itmo.advisor.app.coverage;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.HistoryRecord;

@Service
public class TriggerRecommendationService {
    public record Rule(String description, String expression, int priority) { }
    public record Replay(Instant from, Instant to, long samples, Instant firstSample, Instant lastSample, long firings) { }
    public record Preview(Rule rule, String reason, int incidents, Replay week) {
        static Preview unavailable(String reason) {
            return new Preview(null, reason, 0, null);
        }
    }

    private final ZabbixApi zabbix;
    private final ZabbixWriter writer;
    private final TriggerEvidenceRepository evidence;
    private final Clock clock;

    public TriggerRecommendationService(ZabbixApi zabbix, ZabbixWriter writer, TriggerEvidenceRepository evidence,
                                        Clock clock) {
        this.zabbix = zabbix;
        this.writer = writer;
        this.evidence = evidence;
        this.clock = clock;
    }

    public Preview preview(String itemId) {
        var item = zabbix.monitoredItem(itemId).orElse(null);
        if (item == null || !item.numeric() || item.state() != 0 || item.hosts().isEmpty()) {
            return Preview.unavailable("Нужен поддерживаемый числовой элемент на наблюдаемом хосте.");
        }
        if (zabbix.hasMonitoredTrigger(itemId)) {
            return Preview.unavailable("Для этой метрики уже есть действующий триггер.");
        }
        String host = item.hosts().getFirst().host();
        Instant to = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        var past = evidence.forItem(host, itemId, to.minus(Duration.ofDays(30)), to);
        if (past.incidents() == 0) {
            return Preview.unavailable("За 30 дней нет завершённых разборов с отклонением этой метрики.");
        }
        var threshold = TriggerThreshold.fit(past, item.type()).orElse(null);
        if (threshold == null) {
            return new Preview(null, "Для значений нормы и сбоя из прошлых разборов нет общего порога.",
                    past.incidents(), null);
        }
        Instant from = to.minus(Duration.ofDays(7));
        var counter = new ReplayCounter(threshold);
        // Длинный сбой, начавшийся до окна, не должен стать новым недельным срабатыванием.
        zabbix.latestHistory(item.type(), List.of(itemId), Instant.EPOCH, from.minusSeconds(1), TriggerThreshold.RUN)
                .forEach(counter::advance);
        zabbix.scanHistory(item.type(), itemId, from, to.minusSeconds(1), counter::observe);
        var week = new Replay(from, to, counter.samples, counter.first, counter.last, counter.firings);
        if (counter.samples < TriggerThreshold.RUN || !counter.sawNormal) {
            return new Preview(null, "За неделю недостаточно измерений для проверки возврата к норме.",
                    past.incidents(), week);
        }
        String name = "Advisor: " + item.name();
        if (name.codePointCount(0, name.length()) > 255) {
            name = name.substring(0, name.offsetByCodePoints(0, 255));
        }
        return new Preview(new Rule(name, threshold.expression(host, item.key()), 2), null, past.incidents(), week);
    }

    /** Блокировка действует между экземплярами сервиса, пока Zabbix не вернёт результат создания. */
    @Transactional
    public Optional<String> create(String itemId, Rule approved) {
        evidence.lockItem(itemId);
        var current = preview(itemId);
        if (current.rule() == null || !current.rule().equals(approved)) {
            return Optional.empty();
        }
        var rule = current.rule();
        return Optional.of(writer.createTrigger(rule.description(), rule.expression(), rule.priority(),
                "По отклонениям метрики в завершённых инцидентах Advisor: " + current.incidents()));
    }

    private static final class ReplayCounter {
        private final TriggerThreshold threshold;
        private int consecutive;
        private long samples, firings;
        private Instant first, last;
        private boolean sawNormal;

        ReplayCounter(TriggerThreshold threshold) {
            this.threshold = threshold;
        }

        private void advance(HistoryRecord row) {
            consecutive = threshold.matches(new BigDecimal(row.value()))
                    ? Math.min(TriggerThreshold.RUN, consecutive + 1) : 0;
        }

        private void observe(HistoryRecord row) {
            int previous = consecutive;
            advance(row);
            if (consecutive == TriggerThreshold.RUN && previous < TriggerThreshold.RUN) {
                firings++;
            }
            sawNormal |= consecutive == 0;
            last = Instant.ofEpochSecond(row.clock(), row.ns());
            if (samples++ == 0) {
                first = last;
            }
        }
    }
}
