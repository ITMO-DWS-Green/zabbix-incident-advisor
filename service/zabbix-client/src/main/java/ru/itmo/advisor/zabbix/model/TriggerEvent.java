package ru.itmo.advisor.zabbix.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

/** У PROBLEM есть ссылка на OK. В Zabbix 7.0 автор и правило закрытия возвращаются у OK. */
public record TriggerEvent(String eventid, String objectid, long clock, int ns,
                           @JsonProperty("r_eventid") String recoveryId, String userid, String correlationid,
                           @JsonProperty("c_eventid") String closingEventId) {
    public Instant time() {
        return Instant.ofEpochSecond(clock, ns);
    }

    public boolean selfRecovered() {
        return absent(userid) && absent(correlationid) && absent(closingEventId);
    }

    private static boolean absent(String id) {
        return id == null || "0".equals(id);
    }
}
