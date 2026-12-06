package ru.itmo.advisor.zabbix.model;

import java.util.List;

/** Unexpanded expression: a function ID stays distinct from a literal or a user macro. */
public record TriggerDefinition(String triggerid, String description, String expression,
                                List<Function> functions, List<Item> items, List<HostRef> hosts) {
    public record Function(String functionid, String itemid, String function, String parameter) { }
}
