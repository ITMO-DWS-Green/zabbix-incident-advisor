package ru.itmo.advisor.zabbix.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/** Секунды Zabbix, нулевой r_clock означает отсутствие восстановления. */
public record ProblemPeriod(long eventid, long clock, String name, int severity,
                            @JsonProperty("r_clock") long recoveryClock) {
}
