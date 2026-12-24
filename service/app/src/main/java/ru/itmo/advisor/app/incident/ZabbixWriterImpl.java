package ru.itmo.advisor.app.incident;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.analysis.stream.MetricBaselineProcessor.Reading;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.ProblemUpdate;
import ru.itmo.advisor.zabbix.model.PushValue;

@Component
public class ZabbixWriterImpl implements ZabbixWriter {

    private static final int PUSH_BATCH = 500;
    private static final int RECENT_ACKS = 50_000;
    private record Stamp(String itemId, Instant time) { }

    private final ZabbixApi zabbix;
    private final LinkedHashSet<Stamp> acknowledged = new LinkedHashSet<>();

    public ZabbixWriterImpl(ZabbixApi zabbix) {
        this.zabbix = zabbix;
    }

    @Override
    public void push(String host, String key, Object value) {
        var result = zabbix.push(List.of(PushValue.of(host, key, value)));
        if (!"success".equals(result.response()) || result.data() == null || result.data().size() != 1) {
            throw new ZabbixApiException("Неполный ответ history.push для " + host + "/" + key, null, null);
        }
        var entry = result.data().getFirst();
        if (entry.error() != null || entry.itemid() == null) {
            throw new ZabbixApiException("history.push для " + host + "/" + key + ": " + entry.error(), null, null);
        }
    }

    /** Подтверждение history.push индивидуально даже при response=success. При повторе отправляем остаток. */
    public synchronized void pushMetricReadings(List<Reading> readings) {
        var pending = new LinkedHashMap<Stamp, Reading>();
        for (var reading : readings) {
            var stamp = new Stamp(reading.itemId(), reading.time());
            if (!acknowledged.contains(stamp)) pending.putIfAbsent(stamp, reading);
        }
        var unique = List.copyOf(pending.values());
        String failure = null;
        for (int i = 0; i < unique.size(); i += PUSH_BATCH) {
            var batch = unique.subList(i, Math.min(i + PUSH_BATCH, unique.size()));
            var result = zabbix.push(batch.stream().map(r -> new PushValue(r.itemId(), null, null,
                    Double.toString(r.value()), r.time().getEpochSecond(), r.time().getNano())).toList());
            if (result == null || !"success".equals(result.response()) || result.data() == null
                    || result.data().size() != batch.size()) {
                throw new ZabbixApiException("history.push: неполный ответ на запись нормы", null, null);
            }
            for (int j = 0; j < batch.size(); j++) {
                var sent = batch.get(j);
                var ack = result.data().get(j);
                if (ack == null || !sent.itemId().equals(ack.itemid()) || ack.error() != null) {
                    String reason = ack == null || ack.error() == null ? "нет подтверждения" : ack.error();
                    failure = "history.push: элемент " + sent.itemId() + ": " + reason;
                } else {
                    acknowledged.add(new Stamp(sent.itemId(), sent.time()));
                    if (acknowledged.size() > RECENT_ACKS) acknowledged.removeFirst();
                }
            }
        }
        if (failure != null) throw new ZabbixApiException(failure, null, null);
    }

    @Override
    public void comment(long eventId, String message) {
        zabbix.comment(String.valueOf(eventId), message);
    }

    @Override
    public void markSymptom(long eventId, long causeEventId) {
        if (eventId <= 0 || causeEventId <= 0 || eventId == causeEventId) return;
        String symptom = Long.toString(eventId);
        String cause = Long.toString(causeEventId);
        var events = zabbix.events(List.of(symptom, cause));
        if (events.size() != 2 || events.stream().noneMatch(e -> symptom.equals(e.eventid()))
                || events.stream().noneMatch(e -> cause.equals(e.eventid()))) return;
        for (var event : events) {
            if (event.source() != 0 || event.object() != 0 || event.value() != 1
                    || !"0".equals(event.recoveryEventId()) || !"0".equals(event.causeEventId())) return;
            // Zabbix регистрирует действие раньше обновления cause_eventid.
            // Не повторяем запрос и не отменяем ручное изменение ранга.
            if (event.acknowledges().stream().anyMatch(a ->
                    (a.action() & (ProblemUpdate.RANK_TO_SYMPTOM | ProblemUpdate.RANK_TO_CAUSE)) != 0)) return;
        }
        zabbix.markSymptom(symptom, cause);
    }

    @Override
    public String createTrigger(String description, String expression, int priority, String comments) {
        return zabbix.createTrigger(description, expression, priority, comments);
    }

    @Override
    public void updateTrigger(String triggerId, Map<String, Object> fields) {
        zabbix.updateTrigger(triggerId, fields);
    }
}
