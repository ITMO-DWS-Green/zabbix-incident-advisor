package ru.itmo.advisor.app.coverage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;

/** Срез конфигурации включённых элементов. null в hostsWithoutLinks означает, что карта недоступна. */
public record MonitoringCoverage(int hostCount, int metricCount, List<ItemGap> metricsWithoutTriggers,
                                 List<String> hostsWithoutLogs, List<ItemGap> unsupportedItems,
                                 List<String> hostsWithoutLinks) {
    public record ItemGap(String host, String name, String key, String itemId) { }

    public static MonitoringCoverage empty() {
        return new MonitoringCoverage(0, 0, List.of(), List.of(), List.of(), List.of());
    }

    public static MonitoringCoverage assess(List<HostRef> hosts, List<Item> items, Set<String> triggeredIds,
                                            Optional<ServiceGraph> graph) {
        var hostNames = hosts.stream().collect(Collectors.toMap(HostRef::hostid, HostRef::host));
        var visible = Set.copyOf(hostNames.values());
        var withoutLogs = new HashSet<>(visible);
        var uncovered = new ArrayList<ItemGap>();
        var unsupported = new ArrayList<ItemGap>();
        int metricCount = 0;
        for (Item item : items) {
            String host = hostNames.get(item.hostid());
            if (host == null) {
                continue;
            }
            if (item.state() == 1) {
                unsupported.add(new ItemGap(host, item.name(), item.key(), item.itemid()));
            } else if (item.logSource()) {
                withoutLogs.remove(host);
            }
            if (item.numeric()) {
                metricCount++;
                if (!triggeredIds.contains(item.itemid())) {
                    uncovered.add(new ItemGap(host, item.name(), item.key(), item.itemid()));
                }
            }
        }
        var order = Comparator.comparing(ItemGap::host).thenComparing(ItemGap::key);
        uncovered.sort(order);
        unsupported.sort(order);
        return new MonitoringCoverage(hosts.size(), metricCount, uncovered, withoutLogs.stream().sorted().toList(),
                unsupported, graph.map(g -> isolatedHosts(visible, g)).orElse(null));
    }

    private static List<String> isolatedHosts(Set<String> visible, ServiceGraph graph) {
        var isolated = new HashSet<>(visible);
        graph.dependsOn().forEach((caller, targets) -> {
            if (visible.contains(caller)) {
                for (String target : targets) {
                    if (visible.contains(target) && !caller.equals(target)) {
                        isolated.remove(caller);
                        isolated.remove(target);
                    }
                }
            }
        });
        return isolated.stream().sorted().toList();
    }
}
