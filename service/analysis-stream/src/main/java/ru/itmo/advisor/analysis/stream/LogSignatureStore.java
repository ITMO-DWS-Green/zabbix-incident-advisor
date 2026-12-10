package ru.itmo.advisor.analysis.stream;

import java.time.Instant;
import java.util.Map;

/** Первое появление каждого шаблона ERROR на хосте по времени сбора в Zabbix. */
public interface LogSignatureStore {
    /** Пустой набор у хоста означает, что лог-элемент присылал только обычные записи. */
    void record(Map<String, Map<String, Instant>> byHost);

    /** Число впервые замеченных шаблонов в (after, through], включая нули для известных хостов. */
    Map<String, Long> counts(Instant after, Instant through);
}
