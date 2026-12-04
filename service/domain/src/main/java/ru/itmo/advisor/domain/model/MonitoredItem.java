package ru.itmo.advisor.domain.model;

import java.util.List;

/**
 * Элемент данных Zabbix.
 *
 * @param valueType 0 — дробное, 1 — строка, 2 — лог, 3 — целое, 4 — текст
 * @param kind      счётчик (растёт с трафиком) или датчик (уровень/здоровье); по умолчанию {@link MetricKind#GAUGE}
 */
public record MonitoredItem(String itemId, String host, String name, String key, int valueType, String units,
                            List<Tag> tags, MetricKind kind) {

    public MonitoredItem {
        tags = tags == null ? List.of() : List.copyOf(tags);
        kind = kind == null ? MetricKind.GAUGE : kind;
    }

    /** Совместимость с источниками, которым неизвестен тип метрики — трактуем как датчик. */
    public MonitoredItem(String itemId, String host, String name, String key, int valueType, String units, List<Tag> tags) {
        this(itemId, host, name, key, valueType, units, tags, MetricKind.GAUGE);
    }

    public boolean numeric() {
        return valueType == 0 || valueType == 3;
    }

    public boolean hasTag(String tag) {
        return tags.stream().anyMatch(t -> t.tag().equals(tag));
    }
}
