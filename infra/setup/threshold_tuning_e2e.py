"""Проверка #25 на стенде. Создаёт временный хост с триггером avg и меняет только этот триггер."""
import http.cookiejar
import json
import re
import time
import urllib.parse
import urllib.request
import uuid

from e2e_test import ZABBIX, advisor, wait, zabbix


def main():
    login = zabbix("user.login", {"username": "Admin", "password": "zabbix"})

    def call(method, params):
        return zabbix(method, params, login)

    group = call("hostgroup.get", {"filter": {"name": ["test-server"]}, "output": ["groupid"]})[0]
    host = "ia-threshold-" + uuid.uuid4().hex[:12]
    host_id = call("host.create", {"host": host, "groups": [group]})["hostids"][0]
    try:
        item = call("item.create", {"hostid": host_id, "name": "Latency", "key_": "latency",
                                    "type": 2, "value_type": 0, "units": "ms"})["itemids"][0]
        expr = f"avg(/{host}/latency,1m)>100"
        trigger = call("trigger.create", {"description": host + " latency", "expression": expr,
                                          "priority": 2})["triggerids"][0]

        def push(points):
            response = call("history.push", [{"itemid": item, "value": str(v), "clock": t, "ns": 0}
                                             for t, v in points])
            return len(response["data"]) == len(points) and all("error" not in row for row in response["data"])

        def latest():
            rows = call("history.get", {"itemids": [item], "history": 0, "sortfield": "clock",
                                        "sortorder": "DESC", "limit": 1})
            return int(rows[0]["clock"]) if rows else 0

        def event_at(t):
            events = call("event.get", {"source": 0, "object": 0, "objectids": [trigger], "value": 1,
                                        "time_from": t, "time_till": t, "output": ["eventid"]})
            return events and events[0]["eventid"]

        anchor = int(time.time()) - 120
        wait("элемент доступен в кэше Zabbix", lambda: push([(anchor - 4000, 10)]), 180)
        event_ids = []
        for alarm in (anchor - 1800, anchor):
            points = [(alarm + t, 10 if t < -90 else 40) for t in range(-960, 0, 10)]
            assert push(points)
            wait("норма и начало отклонения записаны", lambda: latest() == alarm - 10, 90)
            assert push([(alarm, 650)])
            event_ids.append(wait("триггер avg сработал на пике", lambda: event_at(alarm), 90))
            assert push([(alarm + 70, 10)])
            wait("триггер восстановился", lambda: call("trigger.get", {"triggerids": [trigger],
                 "output": ["value"]})[0]["value"] == "0", 90)

        def offer():
            p = advisor("/api/trigger-tuning/events/" + event_ids[-1])
            return p if p.get("proposal") and len(p["proposal"]["estimate"]["incidents"]) == 2 else None

        preview = wait("Advisor подкрепил порог двумя разобранными инцидентами", offer, 180)
        proposal = preview["proposal"]
        assert proposal["triggerId"] == trigger and proposal["currentExpression"] == expr
        estimate = proposal["estimate"]
        assert estimate["normalMin"] == estimate["normalMax"] == 10 and estimate["threshold"] == "25"
        print(f"  {expr} → {proposal['proposedExpression']}; норма {estimate['normalMax']} мс")
        assert {e["eventId"] for e in estimate["incidents"]} == set(event_ids)
        for e in estimate["incidents"]:
            incident = advisor("/api/incidents/" + e["incidentId"])
            assert incident["analysisStatus"] == "DONE" and e["gainSeconds"] == 60 and e["valueAtProposedAlarm"] == 30
            print(f"  инцидент {e['incidentId']}, событие {e['eventId']}: на {e['gainSeconds']} с раньше")

        def expression():
            return call("trigger.get", {"triggerids": [trigger], "output": ["expression"],
                                        "expandExpression": True})[0]["expression"]

        assert expression() == expr
        # The same Zabbix session, CSRF check and scoped proxy credential as the confirmation button.
        opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(http.cookiejar.CookieJar()))
        form = urllib.parse.urlencode({"name": "Admin", "password": "zabbix", "enter": "Sign in"}).encode()
        opener.open(ZABBIX + "/index.php", form, timeout=20).close()
        page = opener.open(ZABBIX + "/zabbix.php?action=incidentadvisor.view", timeout=20).read().decode()
        csrf = re.search(r'data-csrf="([^"]+)"', page).group(1)
        body = urllib.parse.urlencode({"path": f"/api/trigger-tuning/{trigger}/apply", "_csrf_token": csrf,
                                      "body": json.dumps({"confirmed": True, "version": preview["version"]})}).encode()
        opener.open(ZABBIX + "/zabbix.php?action=incidentadvisor.api.post", body, timeout=30).close()
        assert expression() == proposal["proposedExpression"]
        print("OK: подтверждённый порог записан в Zabbix")
    finally:
        call("host.delete", [host_id])


if __name__ == "__main__":
    main()
