package ru.itmo.advisor.zabbix.model;

import java.util.List;

/** Ответ host.get с selectTags и selectHostGroups. */
public record Host(String hostid, String host, String name, List<Tag> tags, List<Group> hostgroups,
                   List<HostInterface> interfaces) {
    public Host(String hostid, String host, String name, List<Tag> tags, List<Group> hostgroups) {
        this(hostid, host, name, tags, hostgroups, List.of());
    }

    public Host {
        interfaces = interfaces == null ? List.of() : interfaces;
        tags = tags == null ? List.of() : tags;
        hostgroups = hostgroups == null ? List.of() : hostgroups;
    }

    public record HostInterface(String ip, String dns) { }

    public record Group(String groupid, String name) {
    }
}
