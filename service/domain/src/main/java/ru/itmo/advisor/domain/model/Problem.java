package ru.itmo.advisor.domain.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Проблема Zabbix — одно срабатывание триггера. Инцидент объединяет связанные проблемы.
 *
 * @param eventId    id события проблемы в Zabbix
 * @param resolvedAt когда проблема закрылась; {@code null}, пока открыта
 */
public record Problem(
        long eventId,
        String triggerName,
        int severity,
        List<HostRef> hosts,
        List<Tag> tags,
        Instant startedAt,
        Instant resolvedAt) {

    public Problem {
        triggerName = triggerName == null ? "" : triggerName;
        hosts = hosts == null ? List.of() : List.copyOf(hosts);
        tags = tags == null ? List.of() : List.copyOf(tags);
    }

    /** Проблема из события коннектора. */
    public static Problem of(ZabbixEvent e) {
        return new Problem(e.eventid(), e.name(), e.severity() == null ? 0 : e.severity(), e.hosts(), e.tags(),
                e.time(), null);
    }

    /** Use the exact Zabbix ID even when it exceeds JavaScript's safe integer range. */
    @JsonProperty(value = "eventIdText", access = JsonProperty.Access.READ_ONLY)
    public String eventIdText() {
        return Long.toString(eventId);
    }

    public boolean isOpen() {
        return resolvedAt == null;
    }

    public Problem recoveredAt(Instant time) {
        return new Problem(eventId, triggerName, severity, hosts, tags, startedAt, time);
    }

    /** При наличии точного признака инсталляции переименование триггера не меняет связь. */
    public Optional<Tag> signalTag() {
        for (String key : List.of("itemid", "metric", "error_pattern")) {
            var match = tag(key);
            if (match.isPresent()) return match;
        }
        return Optional.empty();
    }

    public Optional<Tag> tag(String key) {
        return tags.stream().filter(t -> key.equals(t.tag()) && t.value() != null && !t.value().isBlank()).findFirst();
    }

    public String signature() {
        return signalTag().map(t -> t.tag() + "=" + t.value()).orElse("trigger=" + triggerName);
    }

    public boolean sameSignal(Problem other) {
        return (signalTag().isPresent() || !triggerName.isBlank()) && signature().equals(other.signature())
                && hostNames().stream().anyMatch(other.hostNames()::contains);
    }

    /** Технические имена хостов проблемы. */
    public List<String> hostNames() {
        return hosts.stream().map(HostRef::host).toList();
    }
}
