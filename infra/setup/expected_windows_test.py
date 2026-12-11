"""Приёмка #32 на одноразовом Compose-стенде с профилем stand."""
import json
import os
import time
import urllib.request
import uuid
from pathlib import Path

from e2e_test import ADVISOR, UI_TOKEN, advisor, http, wait, zabbix


def replay_history(host, trigger):
    """Три дня истории коннектора, чтобы не ждать несколько суток в CI."""
    now = int(time.time())
    base_id = (1 << 60) + (uuid.uuid4().int % (1 << 55))
    lines = []
    for day in range(1, 4):
        at = now - day * 86400
        event_id = base_id + day
        lines.extend([{"clock": at, "value": 1, "eventid": event_id, "name": trigger, "severity": 3,
                       "hosts": [{"host": host, "name": host}]},
                      {"clock": at + 300, "value": 0, "eventid": event_id + 4, "p_eventid": event_id}])
    token = os.environ.get("ADVISOR_CONNECTOR_TOKEN", "dev-connector-token")
    req = urllib.request.Request(ADVISOR + "/zabbix/connector/events",
                                 data="\n".join(map(json.dumps, lines)).encode(),
                                 headers={"Authorization": "Bearer " + token, "Content-Type": "application/x-ndjson"})
    with urllib.request.urlopen(req, timeout=20) as response:
        assert response.status == 200


def main():
    settings_token = Path(os.environ["RETENTION_TOKEN_FILE"]).read_text().strip()
    headers = {"X-Advisor-Token": UI_TOKEN, "X-Advisor-Retention-Token": settings_token}
    path = ADVISOR + "/api/settings/expected-windows"
    token = Path(os.environ["TOKEN_FILE"]).read_text().strip()
    host = "database"
    host_id = zabbix("host.get", {"filter": {"host": [host]}, "output": ["hostid"]}, token)[0]["hostid"]
    key = "ci.expected." + uuid.uuid4().hex
    trigger = "CI backup " + key
    control = "CI independent alarm " + key
    item = zabbix("item.create", {"hostid": host_id, "name": key, "key_": key, "type": 2, "value_type": 3}, token)
    item_id = item["itemids"][0]
    rule = None

    def push(value):
        rows = zabbix("history.push", [{"itemid": item_id, "value": str(value)}], token)["data"]
        return bool(rows) and "error" not in rows[0]

    def fire(trigger_id, value, description):
        def observed():
            events = zabbix("event.get", {"objectids": [trigger_id], "value": 1, "output": ["eventid"]}, token)
            if events:
                return events[0]["eventid"]
            # The item can accept values before the trigger enters the server's configuration cache.
            push(value)
            return None

        return wait(description, observed, 90, 2)

    def confirmed():
        return next(r for r in http("GET", path, headers=headers)["confirmed"] if r["id"] == rule)

    try:
        triggers = zabbix("trigger.create", [
            {"description": name, "expression": f"last(/{host}/{key})={value}", "priority": 3}
            for name, value in [(trigger, 1), (control, 2)]], token)["triggerids"]
        wait("элемент готов принимать значения", lambda: push(0), 90)
        replay_history(host, trigger)
        proposal = next(s for s in http("GET", path, headers=headers)["suggestions"]
                        if s["window"]["triggerName"] == trigger)
        assert proposal["occurrences"] == 3
        rule = proposal["id"]
        http("POST", f"{path}/{rule}/confirm", headers=headers)
        time.sleep(1)  # событие Zabbix должно начаться после подтверждения даже с точностью до секунды
        problem = fire(triggers[0], 1, "Zabbix зарегистрировал ожидаемое отклонение")
        fire(triggers[1], 2, "Zabbix зарегистрировал независимую тревогу")
        wait("Advisor получил восстановление ожидаемого события", lambda: confirmed()["suppressed"] == 1, 120)

        def incident_problems():
            return [p for i in advisor("/api/incidents") if any(h["host"] == host for h in i["hosts"])
                    for p in advisor("/api/incidents/" + i["id"])["problems"]]

        wait("независимая проблема попала в разбор в том же окне",
             lambda: any(p["triggerName"] == control for p in incident_problems()), 120)
        assert all(str(p["eventId"]) != problem for p in incident_problems())
    finally:
        try:
            if rule is not None:
                http("DELETE", f"{path}/{rule}", headers=headers)
        finally:
            zabbix("item.delete", [item_id], token)


if __name__ == "__main__":
    main()
