package ru.itmo.advisor.analysis.graph;

import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;

public final class EndpointAliases {
    private final Map<String, Map<String, Set<String>>> mappings = new HashMap<>();

    public EndpointAliases(Catalog catalog, Instant asOf) {
        if (catalog.observedAt() == null || catalog.observedAt().isAfter(asOf)) return;
        for (var host : catalog.hosts()) {
            add(host.host(), host.host(), "Zabbix host");
            add(host.name(), host.host(), "Zabbix name");
            host.addresses().forEach(a -> add(a, host.host(), "Zabbix interface"));
            host.tags().stream().filter(t -> "service_alias".equals(t.tag())).forEach(t -> {
                for (String alias : t.value().split(",")) add(alias, host.host(), "service_alias");
            });
        }
    }

    private void add(String endpoint, String host, String source) {
        String key = normalize(endpoint);
        if (!key.isEmpty()) mappings.computeIfAbsent(key, k -> new HashMap<>())
                .computeIfAbsent(host, k -> new LinkedHashSet<>()).add(source);
    }

    public Set<String> resolve(String endpoint) {
        return mappings.getOrDefault(normalize(endpoint), Map.of()).keySet();
    }

    public List<String> sources(String endpoint, String host) {
        return mappings.getOrDefault(normalize(endpoint), Map.of()).getOrDefault(host, Set.of()).stream().sorted().toList();
    }

    /** Сравниваем только имя/IP узла; URL, порт и завершающая точка DNS не определяют сервис. */
    public static String normalize(String value) {
        if (value == null) {
            return "";
        }
        String host = value.trim().toLowerCase(Locale.ROOT);
        int scheme = host.indexOf("://");
        if (scheme >= 0) {
            host = host.substring(scheme + 3);
        }
        host = host.split("[/?#]", 2)[0];
        host = host.substring(host.lastIndexOf('@') + 1);
        if (host.startsWith("[") && host.contains("]")) {
            host = host.substring(1, host.indexOf(']'));
        } else if (host.indexOf(':') == host.lastIndexOf(':')) {
            host = host.replaceFirst(":\\d+$", "");
        }
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }

}
