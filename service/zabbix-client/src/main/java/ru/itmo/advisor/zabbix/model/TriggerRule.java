package ru.itmo.advisor.zabbix.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Исходное выражение с {functionid}. Раскрытие макросов потеряло бы настройки пользователя. */
public record TriggerRule(String triggerid, String description, String expression, String templateid,
                          int flags, int status, @JsonProperty("recovery_mode") int recoveryMode,
                          List<Function> functions, List<Item> items, List<HostRef> hosts) {
    public record Function(String functionid, String itemid, String function, String parameter) { }
}
