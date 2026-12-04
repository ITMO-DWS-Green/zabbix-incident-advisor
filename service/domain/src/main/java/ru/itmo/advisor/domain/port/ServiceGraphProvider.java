package ru.itmo.advisor.domain.port;

import java.util.List;
import ru.itmo.advisor.domain.model.LogSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Tag;

/** Идея 6. Строит карту связей сервисов по тому, что известно о хостах Zabbix. Модуль analysis-graph. */
public interface ServiceGraphProvider {

    /** Связи по тегам и группам — без строк логов. */
    ServiceGraph build(List<HostInfo> hosts);

    /**
     * Связи по тегам и группам плюс восстановление из логов (#14). Строки логов позволяют
     * достроить рёбра, которых нет в тегах (например, лог одного сервиса называет его зависимость).
     * Реализации без поддержки логов по умолчанию строят только по хостам.
     */
    default ServiceGraph build(List<HostInfo> hosts, List<LogSeries> logs) {
        return build(hosts);
    }

    /** Хост Zabbix с тегами и группами. */
    record HostInfo(String host, String name, List<Tag> tags, List<String> groups) {
    }
}
