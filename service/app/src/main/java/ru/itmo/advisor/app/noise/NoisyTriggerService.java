package ru.itmo.advisor.app.noise;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.TriggerEvent;

@Service
public class NoisyTriggerService {
    private static final int PAGE_SIZE = 500;
    private static final int MIN_SHORT_RECOVERIES = 3;
    private final ZabbixApi zabbix;
    private final ZabbixWriter writer;
    private final Clock clock;

    public NoisyTriggerService(ZabbixApi zabbix, ZabbixWriter writer, Clock clock) {
        this.zabbix = zabbix;
        this.writer = writer;
        this.clock = clock;
    }

    public record Row(String triggerId, String name, long firings, long closed, double meanSeconds,
                      long shortRecoveries, double shortShare, List<TriggerSuggestion> suggestions) { }
    public record Report(Instant from, Instant to, int shortMinutes, int minShortRecoveries, List<Row> rows) { }

    public Report report(int shortMinutes) {
        return report(shortMinutes, null);
    }

    private Report report(int shortMinutes, String triggerId) {
        Instant to = clock.instant();
        Instant from = to.minus(Duration.ofDays(7));
        Duration shortLimit = Duration.ofMinutes(shortMinutes);
        Map<String, Counts> counts = new HashMap<>();
        String firstId = "1";
        while (true) {
            var problems = zabbix.triggerProblems(from, to, firstId, PAGE_SIZE, triggerId);
            var recoveryIds = problems.stream().map(TriggerEvent::recoveryId)
                    .filter(id -> id != null && !id.equals("0")).distinct().toList();
            Map<String, TriggerEvent> recoveries = new HashMap<>();
            if (!recoveryIds.isEmpty()) {
                zabbix.triggerRecoveries(recoveryIds).forEach(ok -> recoveries.put(ok.eventid(), ok));
            }
            for (var problem : problems) {
                if (!problem.time().isBefore(from) && !problem.time().isAfter(to)) {
                    counts.computeIfAbsent(problem.objectid(), ignored -> new Counts())
                            .add(problem, recoveries.get(problem.recoveryId()), to, shortLimit);
                }
            }
            if (problems.size() < PAGE_SIZE) {
                break;
            }
            firstId = new BigInteger(problems.getLast().eventid()).add(BigInteger.ONE).toString();
        }

        var ids = counts.entrySet().stream().filter(e -> e.getValue().quick >= MIN_SHORT_RECOVERIES)
                .map(Map.Entry::getKey).toList();
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += PAGE_SIZE) {
            for (var rule : zabbix.triggerRules(ids.subList(i, Math.min(i + PAGE_SIZE, ids.size())))) {
                var c = counts.get(rule.triggerid());
                rows.add(new Row(rule.triggerid(), rule.description(), c.firings, c.closed,
                        c.totalSeconds / c.closed, c.quick, (double) c.quick / c.firings,
                        TriggerSuggestion.forRule(rule, shortMinutes)));
            }
        }
        rows.sort(Comparator.comparingLong(Row::shortRecoveries).reversed()
                .thenComparing(Comparator.comparingDouble(Row::shortShare).reversed()).thenComparing(Row::triggerId));
        return new Report(from, to, shortMinutes, MIN_SHORT_RECOVERIES, rows);
    }

    /** Повторно проверяем историю и именно тот вариант, который оператор видел перед подтверждением. */
    public synchronized boolean apply(String triggerId, int shortMinutes, TriggerSuggestion preview) {
        for (var row : report(shortMinutes, triggerId).rows()) {
            for (var current : row.suggestions()) {
                if (row.triggerId().equals(triggerId) && current.equals(preview)) {
                    writer.updateTrigger(triggerId, current.fields());
                    return true;
                }
            }
        }
        return false;
    }

    private static final class Counts {
        long firings;
        long closed;
        long quick;
        double totalSeconds;

        void add(TriggerEvent problem, TriggerEvent recovery, Instant to, Duration shortLimit) {
            firings++;
            if (recovery == null || recovery.time().isAfter(to)) {
                return;
            }
            Duration elapsed = Duration.between(problem.time(), recovery.time());
            if (elapsed.isNegative()) {
                return;
            }
            closed++;
            totalSeconds += elapsed.toNanos() / 1_000_000_000.0;
            if (elapsed.compareTo(shortLimit) < 0 && recovery.selfRecovered()
                    && problem.objectid().equals(recovery.objectid())) {
                quick++;
            }
        }
    }
}
