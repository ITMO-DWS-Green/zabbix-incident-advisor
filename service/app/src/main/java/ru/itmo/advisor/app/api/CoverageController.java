package ru.itmo.advisor.app.api;

import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.itmo.advisor.app.coverage.MonitoringCoverage;
import ru.itmo.advisor.app.incident.ServiceGraphCache;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.HostRef;

@RestController
public class CoverageController {
    private final ZabbixApi zabbix;
    private final ServiceGraphCache graphs;

    public CoverageController(ZabbixApi zabbix, ServiceGraphCache graphs) {
        this.zabbix = zabbix;
        this.graphs = graphs;
    }

    /** Модуль сам получает разрешённые hostid из сессии Zabbix. */
    @PostMapping("/api/coverage")
    public MonitoringCoverage coverage(@RequestBody List<String> visibleHostIds) {
        if (visibleHostIds.isEmpty()) {
            return MonitoringCoverage.empty();
        }
        try {
            var hosts = zabbix.monitoredHosts(visibleHostIds);
            if (hosts.isEmpty()) {
                return MonitoringCoverage.empty();
            }
            var ids = hosts.stream().map(HostRef::hostid).toList();
            return MonitoringCoverage.assess(hosts, zabbix.coverageItems(ids), zabbix.monitoredTriggerItemIds(ids),
                    graphs.available());
        } catch (ZabbixApiException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Не удалось получить конфигурацию Zabbix", e);
        }
    }
}
