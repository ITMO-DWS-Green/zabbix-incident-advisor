package ru.itmo.advisor.zabbix.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;

/** Ответ item.get с selectTags и selectHosts. */
public record Item(
        String itemid,
        String hostid,
        String name,
        @JsonProperty("key_") String key,
        @JsonProperty("value_type") int valueType,
        String units,
        List<Tag> tags,
        List<HostRef> hosts,
        String lastvalue,
        Long lastclock,
        int status,
        int state) {

    public static final String BASELINE_TAG = "advisor.derived";

    public boolean baselineOutput() {
        return tags.stream().anyMatch(tag -> BASELINE_TAG.equals(tag.tag()));
    }

    public Item {
        tags = tags == null ? List.of() : tags;
        hosts = hosts == null ? List.of() : hosts;
    }

    public ValueType type() {
        return ValueType.of(valueType);
    }

    public boolean numeric() {
        return valueType == ValueType.FLOAT.code() || valueType == ValueType.UNSIGNED.code();
    }

    public boolean logSource() {
        return valueType == ValueType.LOG.code()
                || ((valueType == ValueType.TEXT.code() || valueType == ValueType.CHAR.code())
                && tags.contains(new Tag("component", "logs")));
    }
}
