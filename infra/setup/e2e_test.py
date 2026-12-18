"""Сквозная проверка всей цепочки на поднятом compose (с профилем stand):

сбой на test-server → триггеры Zabbix → коннектор → один инцидент на каскад → разбор →
комментарий к проблеме в Zabbix → оповещение с разбором в чат команды (заглушки Telegram и VK Teams) →
разметка сбоя от test-server → отчёт о точности.
"""
import json
import math
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime

from setup import SIGNATURE_KEY, STAND as STAND_HOSTS

ZABBIX = os.environ.get("ZABBIX_URL", "http://localhost:8070")
ADVISOR = os.environ.get("ADVISOR_URL", "http://localhost:8095")
STAND = os.environ.get("STAND_URL", "http://localhost:8090")
DEFAULT_UI_TOKEN = "dev-ui-token"
UI_TOKEN = os.environ.get("ADVISOR_UI_TOKEN") or DEFAULT_UI_TOKEN
TELEGRAM = os.environ.get("TELEGRAM_STUB_URL", "http://localhost:8088")
FAULT_SECONDS = 150
PREFIX = "[incident-advisor]"
# Совпадает со справочником команд в setup.py и TELEGRAM_CHAT_IDS в compose.yaml.
SOURCE_TEAM_CHAT = os.environ.get("SOURCE_TEAM_CHAT", "-1004")  # database → команда data


def http(method, url, body=None, headers=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method,
                                 headers={"Content-Type": "application/json", **(headers or {})})
    with urllib.request.urlopen(req, timeout=20) as resp:
        text = resp.read().decode()
        return json.loads(text) if text else None


def advisor(path):
    return http("GET", ADVISOR + path, headers={"X-Advisor-Token": UI_TOKEN})


def check_wrong_ui_token():
    wrong_token = DEFAULT_UI_TOKEN if UI_TOKEN != DEFAULT_UI_TOKEN else uuid.uuid4().hex
    try:
        http("GET", ADVISOR + "/api/info", headers={"X-Advisor-Token": wrong_token})
    except urllib.error.HTTPError as error:
        if error.code == 401:
            print("OK: API отклоняет неверный UI-токен")
            return
        raise
    raise AssertionError("API принял неверный UI-токен")


def zabbix(method, params, token=None):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    body = {"jsonrpc": "2.0", "method": method, "params": params, "id": 1}
    req = urllib.request.Request(ZABBIX + "/api_jsonrpc.php", data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json-rpc", **headers})
    with urllib.request.urlopen(req, timeout=20) as resp:
        answer = json.load(resp)
    if "error" in answer:
        raise RuntimeError(answer["error"])
    return answer["result"]


def wait(what, check, seconds, interval=10):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            result = check()
            if result:
                print(f"OK: {what}")
                return result
        except Exception as e:  # noqa: BLE001 — стенд ещё поднимается
            print(f"  ...{what}: {e}")
        time.sleep(interval)
    sys.exit(f"НЕ ДОЖДАЛИСЬ: {what}")


def module_session():
    import http.cookiejar
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    form = urllib.parse.urlencode({"name": "Admin", "password": "zabbix", "enter": "Sign in"}).encode()
    opener.open(ZABBIX + "/index.php", form, timeout=20).read()
    return opener


def check_module_page():
    """Входим в веб-интерфейс как человек и открываем страницу модуля и его прокси."""
    opener = module_session()
    page = opener.open(ZABBIX + "/zabbix.php?action=incidentadvisor.view", timeout=20).read().decode()
    assert 'id="incident-advisor"' in page, "страница модуля не отрисовалась"
    assert "incident-advisor.js" in page, "JS модуля не подключился"
    proxied = module_get(opener, "/api/info")
    assert proxied.get("zabbixVersion"), "прокси модуля не получил версию Zabbix от сервиса"
    assert 'action=incidentadvisor.coverage' in page, "из модуля нет перехода на покрытие"
    coverage = opener.open(ZABBIX + "/zabbix.php?action=incidentadvisor.coverage", timeout=20).read().decode()
    assert 'id="metricsWithoutTriggers"' in coverage and "testserver.rps" in coverage, \
        "на странице покрытия не видно метрики без триггера"
    report = json.loads(opener.open(
        ZABBIX + "/zabbix.php?action=incidentadvisor.api.get&path=/api/coverage", timeout=20).read())
    uncovered = {(row["host"], row["key"]) for row in report["metricsWithoutTriggers"]}
    for host in ("gateway", "orders", "payments", "database"):
        assert (host, "testserver.rps") in uncovered, f"пропущена метрика без триггера на {host}"
        assert (host, "testserver.error_rate") not in uncovered, f"пропущен действующий триггер на {host}"
    return opener


def check_semantic_group(token, ui):
    """Два разных триггера на одном измерении проходят через Zabbix и появляются в одной карточке модуля."""
    host = "semantic-" + uuid.uuid4().hex[:12]
    group = zabbix("hostgroup.get", {"filter": {"name": ["test-server"]}, "output": ["groupid"]}, token)[0]
    hostid = zabbix("host.create", {"host": host, "groups": [group]}, token)["hostids"][0]

    def module(path):
        url = ZABBIX + "/zabbix.php?action=incidentadvisor.api.get&path=" + path
        with ui.open(url, timeout=20) as response:
            return json.load(response)

    try:
        key = "advisor.semantic.probe"
        item = zabbix("item.create", {"hostid": hostid, "name": "Проверка доступности", "key_": key,
                                      "type": 2, "value_type": 3, "delay": "0"}, token)["itemids"][0]
        titles = [f"{host}: сервис недоступен", f"{host}: нет ответа больше минуты"]
        zabbix("trigger.create", [{"description": title, "expression": f"last(/{host}/{key}){condition}",
                                   "priority": 3} for title, condition in zip(titles, ["=1", ">0"])], token)

        def push(value):
            entry = zabbix("history.push", [{"itemid": item, "value": str(value)}], token)["data"][0]
            if "error" in entry:
                raise RuntimeError(entry["error"])

        def observed():
            push(1)
            rows = [r for r in module("/api/incidents") if any(h["host"] == host for h in r["hosts"])]
            return rows if sum(r["problemCount"] for r in rows) >= 2 else None

        rows = wait("обе тревоги доступны в модуле Zabbix", observed, 180)
        assert len(rows) == 1 and rows[0]["problemCount"] == 2, f"ожидалась одна карточка с двумя проблемами: {rows}"
        path = "/api/incidents/" + rows[0]["id"]
        problems = module(path)["problems"]
        assert {p["triggerName"] for p in problems} == set(titles), problems
        assert len({p["eventId"] for p in problems}) == 2, problems
        print(f"  один инцидент {rows[0]['id']}, события {[p['eventId'] for p in problems]}")

        def resolved():
            push(0)
            return module(path)["status"] == "RESOLVED"

        wait("карточка закрыта после восстановления обоих триггеров", resolved, 120)
    finally:
        zabbix("host.delete", [hostid], token)


def module_get(opener, path):
    query = urllib.parse.urlencode({"action": "incidentadvisor.api.get", "path": path})
    with opener.open(ZABBIX + "/zabbix.php?" + query, timeout=20) as resp:
        return json.load(resp)


def check_shift(opener, token, end, problem_id, expect_open):
    start = end - 12 * 3600
    report = module_get(opener, f"/api/shift-summary?from={start}&to={end}")
    # Независимая сверка с журналом событий Zabbix, включая восстановленные после конца смены.
    events = zabbix("event.get", {"value": 1, "problem_time_from": start, "problem_time_till": end - 1,
                                  "output": ["eventid", "clock", "r_eventid"]}, token)
    recovery_ids = {e["r_eventid"] for e in events if e["r_eventid"] != "0"}
    recoveries = zabbix("event.get", {"eventids": list(recovery_ids), "output": ["eventid", "clock"]},
                        token) if recovery_ids else []
    clocks = {r["eventid"]: int(r["clock"]) for r in recoveries}
    resolved = {e["eventid"] for e in events if start <= clocks.get(e["r_eventid"], end) < end}
    opened = {e["eventid"] for e in events} - resolved
    assert str(problem_id) in (opened if expect_open else resolved), (problem_id, events)
    assert report["open"]["total"] == len(opened) and report["resolved"]["total"] == len(resolved), report
    assert report["started"]["total"] == sum(int(e["clock"]) >= start for e in events), report
    for key in ("started", "open", "resolved", "analyses"):
        assert len(report[key]["examples"]) == min(2, report[key]["total"]), report
    print("Сводка за 12 часов:", json.dumps(report, ensure_ascii=False))
    return report


def check_noisy_trigger(token):
    """Три реальных пары PROBLEM/OK на отдельном траппере, предпросмотр и запись через модуль."""
    group = zabbix("hostgroup.get", {"filter": {"name": "test-server"}, "output": ["groupid"]}, token)[0]
    host = f"advisor-noise-e2e-{time.time_ns()}"
    hostid = zabbix("host.create", {"host": host, "groups": [group]}, token)["hostids"][0]
    try:
        itemid = zabbix("item.create", {"hostid": hostid, "name": "Noise test", "key_": "noise.test",
                                        "type": 2, "value_type": 3}, token)["itemids"][0]
        original = f"last(/{host}/noise.test)>10"
        triggerid = zabbix("trigger.create", {"description": host, "expression": original}, token)["triggerids"][0]

        def push(value):
            entry = zabbix("history.push", [{"itemid": itemid, "value": str(value)}], token)["data"][0]
            return "error" not in entry

        def rule():
            return zabbix("trigger.get", {"triggerids": [triggerid], "output": ["expression", "value"],
                                          "expandExpression": True}, token)[0]

        wait("траппер готов", lambda: push(0), 90, 2)
        for value in [20, 0] * 3:
            assert push(value), "Zabbix отклонил значение траппера"
            wait(f"триггер перешёл в {'PROBLEM' if value else 'OK'}",
                 lambda: int(rule()["value"]) == int(value > 10), 45, 1)

        opener = module_session()
        base = ZABBIX + "/zabbix.php?action=incidentadvisor."
        page = opener.open(base + "noise", timeout=20).read().decode()
        assert 'data-page="noise"' in page, "страница рейтинга не открылась"
        csrf = re.search(r'data-csrf="([^"]+)"', page)[1]
        report = json.load(opener.open(base + "api.get&path=/api/noisy-triggers", timeout=30))
        row = next(r for r in report["rows"] if r["triggerId"] == triggerid)
        assert row["firings"] == row["closed"] == row["shortRecoveries"] == 3 and row["shortShare"] == 1, row
        assert row["canApply"] and rule()["expression"] == original
        suggestion = next(s for s in row["suggestions"] if s["kind"] == "THRESHOLD")
        payload = {"shortMinutes": 5, "suggestion": suggestion}

        def apply(confirmed):
            form = urllib.parse.urlencode({"path": f"/api/noisy-triggers/{triggerid}/apply", "_csrf_token": csrf,
                                           "body": json.dumps({**payload, "confirmed": confirmed})}).encode()
            return opener.open(base + "api.post", form, timeout=30)

        try:
            apply(False).close()
            raise AssertionError("Сервис принял изменение без подтверждения")
        except urllib.error.HTTPError as error:
            assert error.code == 400, error.code
        assert rule()["expression"] == original
        apply(True).close()
        assert rule()["expression"] == suggestion["after"]
        print("OK: 3 из 3 самовосстановлений, выражение изменилось только после подтверждения в модуле")
    finally:
        zabbix("host.delete", [hostid], token)


def log_lines(token, host, since):
    """Строки лог-элемента хоста (агент читает файл сервиса) с момента since."""
    item = zabbix("item.get", {"host": host, "filter": {"value_type": 2}, "output": ["itemid"]}, token)
    assert item, f"у хоста {host} нет лог-элемента"
    rows = zabbix("history.get", {"history": 2, "itemids": [item[0]["itemid"]], "time_from": int(since),
                                  "output": "extend", "limit": 5000}, token)
    return [r["value"] for r in rows]


def signature_history(token, itemids, since):
    return zabbix("history.get", {"history": 3, "itemids": list(itemids), "time_from": int(since),
                                  "output": ["itemid", "clock", "value"]}, token)


def native_metric_graph(token, since):
    """На штатном графике database есть исходная задержка и норма с тем же временем измерения."""
    def items(keys):
        rows = zabbix("item.get", {"host": "database", "filter": {"key_": keys},
                                   "output": ["key_", "itemid", "units", "type", "value_type"]}, token)
        return {r["key_"]: r for r in rows}

    source = items(["testserver.latency"])["testserver.latency"]
    source_id = source["itemid"]
    keys = [f"advisor.norm[{source_id}]", f"advisor.deviation[{source_id}]"]
    targets = items(keys)
    norm, delta = [targets[k]["itemid"] for k in keys]
    assert all(int(r["type"]) == 2 and int(r["value_type"]) == 0 and r["units"] == source["units"]
               for r in targets.values()), "ошибка типа или единиц траппера"
    graphs = zabbix("graph.get", {"itemids": [norm], "output": ["name"], "selectGraphItems": ["itemid"]}, token)
    assert any({source_id, norm} <= {line["itemid"] for line in g["gitems"]} for g in graphs), graphs
    data = zabbix("history.get", {"history": 0, "itemids": [source_id, norm, delta], "time_from": int(since),
                                  "output": ["itemid", "clock", "ns", "value"]}, token)
    series = {item: {} for item in (source_id, norm, delta)}
    for row in data:
        series[row["itemid"]][row["clock"], row["ns"]] = float(row["value"])
    common = series[source_id].keys() & series[norm].keys() & series[delta].keys()
    return len(common) >= 2 and all(math.isclose(series[source_id][t] - series[norm][t], series[delta][t],
                                                 rel_tol=1e-8, abs_tol=1e-8) for t in common)


def main():
    info = wait("сервис видит Zabbix", lambda: (i := advisor("/api/info")).get("zabbixVersion") and i, 300)
    print(f"  {info}")
    ui = wait("страница модуля и прокси в сервис работают", check_module_page, 120)
    check_wrong_ui_token()
    wait("стенд отвечает", lambda: http("GET", STAND + "/chaos/status")["stats"]["requests"] > 0, 300)
    token = zabbix("user.login", {"username": "Admin", "password": "zabbix"})
    master = zabbix("item.get", {"host": "database", "filter": {"key_": "testserver.error_rate"},
                                 "output": ["itemid", "hostid"]}, token)[0]
    # У копии тот же реальный поток 5xx, но собственный itemid и ни одного правила.
    item_id = zabbix("item.create", {"hostid": master["hostid"], "name": "Метрика приёмки #29",
                                    "key_": f"advisor.e2e.blind.{time.time_ns()}", "type": 18, "value_type": 0,
                                    "master_itemid": master["itemid"]}, token)["itemids"][0]
    try:
        check_cascade(token, ui, item_id)
        check_trigger_recommendation(token, item_id)
    finally:
        zabbix("item.delete", [item_id], token)
    print("ВСЯ ЦЕПОЧКА РАБОТАЕТ")


def check_notifications(card):
    def notified(path):
        """Действие Zabbix по тегу team шлёт комментарий-разбор в чат команды источника, а не во все чаты."""
        try:
            with urllib.request.urlopen(TELEGRAM + path, timeout=20) as resp:
                lines = resp.read().decode()
        except Exception:  # noqa: BLE001 — заглушка ещё не получила сообщение
            return None
        messages = [json.loads(l) for l in lines.splitlines() if l.strip()]
        event_ids = {str(p["eventId"]) for p in card["problems"]}
        hits = []
        for message in messages:
            body = message["body"]
            text = body.get("text", "")
            event = re.search(r"&(?:amp;)?eventid=(\d+)", text)
            if event and event[1] in event_ids:
                hits.append(body)
        return hits

    for channel, path, key, chat in (("Telegram", "/messages", "chat_id", SOURCE_TEAM_CHAT),
                                     ("VK Teams", "/vkteams/messages", "chatId", "data@chat.agent")):
        hits = wait(f"разбор пришёл в {channel}", lambda: notified(path), 180)
        assert {str(m[key]) for m in hits} == {chat}, f"{channel}: разбор ушёл в чужой чат"
        assert all("Вероятный источник: database" in m["text"] for m in hits)
        print(f"  разбор доставлен в чат команды data ({chat})")


def check_cascade(token, ui, item_id):
    baseline_started = time.time()
    items = zabbix("item.get", {"filter": {"key_": [SIGNATURE_KEY]}, "selectHosts": ["host"],
                                "output": ["itemid"]}, token)
    signature_items = {i["hosts"][0]["host"]: i["itemid"] for i in items}
    ids = {signature_items[h] for h in STAND_HOSTS}
    db_item = signature_items["database"]
    trigger, = zabbix("trigger.get", {"itemids": [db_item], "output": ["triggerid"]}, token)

    def healthy_signatures():
        rows = signature_history(token, ids, time.time() - 45)
        return {r["itemid"] for r in rows} == ids and all(int(r["value"]) == 0 for r in rows)

    check_semantic_group(token, ui)

    def has_clean_reference():
        # The detector keeps five minutes for symptoms preceding the first trigger.
        # Start the fault only after the new dependent item has a measured clean reference before that window.
        cutoff = int(time.time()) - 300
        rows = zabbix("history.get", {"history": 0, "itemids": [item_id], "time_from": int(baseline_started),
                                      "time_till": cutoff, "output": ["clock", "value"],
                                      "sortfield": "clock", "sortorder": "DESC", "limit": 40}, token)
        if len(rows) < 5 or any(float(row["value"]) != 0 for row in rows):
            return False
        return int(rows[0]["clock"]) - int(rows[-1]["clock"]) >= 90

    wait("у новой метрики есть измеренный здоровый фон перед окном первых симптомов", has_clean_reference, 560, 5)
    wait("на обычном трафике все четыре счётчика новых сигнатур равны нулю", healthy_signatures, 90)

    token = zabbix("user.login", {"username": "Admin", "password": "zabbix"})
    input_keys = {"testserver.rps", "testserver.error_rate", "testserver.client_error_rate", "testserver.latency",
                  "testserver.cpu", "testserver.heap", "testserver.log_errors", "testserver.recent_start"}
    inputs = zabbix("item.get", {"host": "database", "filter": {"key_": sorted(input_keys)},
                                 "output": ["key_", "lastclock", "error"]}, token)
    fresh = {i["key_"] for i in inputs if int(i["lastclock"]) >= time.time() - 60}
    assert fresh == input_keys, f"пропущены входы модели: {input_keys - fresh}; {inputs}"
    items = zabbix("item.get", {"host": "database", "filter": {"key_": ["advisor.anomaly.score"]},
                                "output": ["itemid", "hostid"]}, token)
    score_item = items[0]
    assert zabbix("graph.get", {"itemids": [score_item["itemid"]], "filter": {"name": ["Аномальность сервиса"]},
                                "output": ["graphid"]}, token), "нет графика аномальности"

    def scores_since(since):
        return [float(r["value"]) for r in zabbix("history.get", {"itemids": [score_item["itemid"]], "history": 0,
                "time_from": int(since), "output": ["value"]}, token)]

    baseline = scores_since(baseline_started)
    assert baseline and min(baseline) < 4, f"нет здоровой оценки в истории Zabbix: {baseline}"
    started = time.time()
    http("POST", STAND + "/chaos/scenario?target=database",
         {"type": "ERRORS_5XX", "rate": 1.0, "durationSeconds": FAULT_SECONDS, "scenarioId": "ci-e2e"})
    print("Включён сбой: database отвечает 500 на все запросы")

    def signature_events(value):
        return zabbix("event.get", {"source": 0, "object": 0, "objectids": [trigger["triggerid"]],
                                    "value": value, "time_from": int(started), "output": ["eventid"]}, token)

    def new_signatures():
        return max((int(row["value"]) for row in signature_history(token, [db_item], started)), default=0)

    count = wait("сбой дал новые сигнатуры ERROR на database", new_signatures, 120)
    print(f"  {SIGNATURE_KEY} на database: {count}")
    wait("штатный триггер новых сигнатур открыл проблему", lambda: signature_events(1), 120)

    def fault_problems(problems):
        return [p for p in problems if "5xx" in p["triggerName"]
                and datetime.fromisoformat(p["startedAt"]).timestamp() >= int(started)]

    def fault_incidents():
        # У каскада первым может сработать триггер логов. Метрику 5xx ищем среди проблем эпизода.
        return [i for i in advisor("/api/incidents")
                if fault_problems(advisor(f"/api/incidents/{i['id']}")["problems"])]


    incident = wait("инцидент разобран", lambda: next((i for i in fault_incidents()
                    if i["analysisStatus"] == "DONE"), None), 480)
    print(f"  {incident['triggerName']}: источник {incident['topSuspect']}; {incident['summary']}")

    assert incident["topSuspect"] == "database", f"неверный источник каскада: {incident}"
    detail = advisor(f"/api/incidents/{incident['id']}")
    assert any(d["host"] == "database" for d in detail["analysis"]["deviations"]), \
        "детектор не обнаружил отклонение database"

    def cascade_merged():
        card = advisor(f"/api/incidents/{incident['id']}")
        hosts = {h["host"] for p in fault_problems(card["problems"]) for h in p["hosts"]}
        return len(hosts) >= 2 and card["analysisStatus"] == "DONE" and card

    card = wait("разобран каскад от database с проблемами нескольких сервисов", cascade_merged, 120)
    impact = card["impact"]
    assert impact["source"] == "database" and impact["status"] in ("AVAILABLE", "PARTIAL"), impact
    services = impact["services"]
    assert [(s["host"], s["distance"]) for s in services] == [("orders", 1), ("payments", 1), ("gateway", 2)], services
    for service in services:
        expected = [{"eventId": p["eventId"], "triggerName": p["triggerName"]} for p in card["problems"]
                    if any(h["host"] == service["host"] for h in p["hosts"])]
        assert service["problems"] == expected, service
    print(f"  зависимые сервисы и их проблемы: {services}")
    others = [i["triggerName"] for i in fault_incidents() if i["id"] != incident["id"]]
    if others:
        sys.exit(f"каскад разбит на несколько инцидентов: лишние {others}")

    anomaly_trigger = zabbix("trigger.get", {"hostids": [score_item["hostid"]],
                     "filter": {"description": ["database: аномальное сочетание метрик"]}, "output": ["triggerid"]}, token)[0]
    wait("оценка группы выше порога, штатный триггер Zabbix открыл проблему", lambda:
         any(v > 4 for v in scores_since(started)) and zabbix("event.get", {"objectids": [anomaly_trigger["triggerid"]],
             "time_from": int(started), "value": 1, "output": ["eventid"]}, token), 120)

    wait("штатный график содержит метрику и норму, отклонение совпадает по времени и значению",
         lambda: native_metric_graph(token, baseline_started), 120)

    def commented():
        events = zabbix("event.get", {"eventids": [str(incident["problemEventId"])],
                                      "select_acknowledges": "extend"}, token)
        return any(PREFIX in a["message"] for e in events for a in e["acknowledges"])

    wait("разбор записан комментарием к проблеме в Zabbix", commented, 120)

    note = "Проверили ответы database при сбое ci-e2e"
    zabbix("event.acknowledge", {"eventids": [str(incident["problemEventId"])], "action": 4, "message": note}, token)

    check_notifications(card)

    def log_evidence():
        evidence = advisor(f"/api/incidents/{incident['id']}")["analysis"]["logEvidence"]
        return any(e["host"] == "database" and "Unhandled exception" in e["example"] for e in evidence) and evidence

    evidence = wait("в разборе есть строка с исключением из database", log_evidence, 120)
    for row in evidence:
        assessment = row["assessment"]
        assert assessment["observed"]["count"] == row["count"] and assessment["observed"]["seconds"] > 0
        assert assessment["reason"] and assessment["limitation"] and assessment["strength"]
    noise = [e["example"] for e in evidence if " INFO " in e["example"]]
    if noise:
        sys.exit(f"в доказательствах из логов обычные INFO: {noise}")
    print(f"  строк логов в разборе: {len(evidence)}")

    def logs_arrived():
        # источник сбоя пишет исключение 5xx, вызывающие — «downstream … responded»
        source = [l for l in log_lines(token, "database", started) if "Unhandled exception" in l]
        callers = [l for l in log_lines(token, "payments", started) if "downstream database" in l]
        return (source and callers) and (len(source), len(callers))

    counts = wait("строки логов сбоя дошли до Zabbix (database и payments)", logs_arrived, 120)
    assert not any("chaos.ChaosService - Scenario " in line for line in log_lines(token, "database", started)), (
        "Служебная строка инъекции раскрыла источник сбоя в истории Zabbix"
    )
    print(f"  строк с исключением на database: {counts[0]}, с «downstream database» на payments: {counts[1]}")

    remaining = FAULT_SECONDS - (time.time() - started) + 20
    if remaining > 0:
        time.sleep(remaining)
    report = wait("разметка сбоя пришла и учтена в отчёте",
                  lambda: (r := advisor("/api/evaluation?scenarioId=ci-e2e"))["faults"] >= 1 and r, 180)
    print(f"  отчёт: {report}")
    wait("по истечении пяти минут триггер новых сигнатур восстановился", lambda: signature_events(0), 360)
    def resolved():
        detail = advisor(f"/api/incidents/{incident['id']}")
        return detail if detail["status"] == "RESOLVED" and detail["analysisStatus"] == "DONE" else None

    closed = wait("все проблемы каскада закрыты, итоговый разбор готов", resolved, 240)
    query = urllib.parse.urlencode({"action": "incidentadvisor.api.get", "path": f"/api/incidents/{closed['id']}/postmortem"})
    with ui.open(ZABBIX + "/zabbix.php?" + query, timeout=20) as response:
        markdown = json.load(response)["markdown"]
    for fact in ("## Хронология", "## Причина", "## Влияние", "## Что сделали", "Инцидент закрыт",
                 "Отклонение метрики database", note, "Admin", "Оповещение #", "отправлено"):
        assert fact in markdown, f"В пост-мортеме отсутствует: {fact}"
    timeline, _ = markdown.split("## Причина", 1)
    assert "автокомментарий №1" in timeline and "## Автокомментарии Advisor" in markdown
    for problem in closed["problems"]:
        assert f"#{problem['eventId']} · Сработал триггер" in markdown
    assert "История Zabbix доступна частично" not in markdown
    print(f"Пост-мортем получен через модуль Zabbix: {len(markdown)} символов, проблем: {len(closed['problems'])}")
    if summary_path := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(summary_path, "a", encoding="utf-8") as summary:
            summary.write(markdown + "\n")
    def resolved_incident():
        current = advisor(f"/api/incidents/{incident['id']}")
        return current if current["resolvedAt"] and current["analysisStatus"] == "DONE" else None

    resolved = wait("каскад закрыт и разобран", resolved_incident, 180)
    during = int(datetime.fromisoformat(resolved["startedAt"]).timestamp()) + 1
    check_shift(ui, token, during, incident["problemEventId"], True)
    ready_at = datetime.fromisoformat(resolved["analysis"]["completedAt"]).timestamp()
    wait("конец смены включает готовый разбор", lambda: int(time.time()) > ready_at, 30)
    handover = check_shift(ui, token, int(time.time()), incident["problemEventId"], False)
    assert handover["analyses"]["total"] >= 1, handover
    assert any(a["incidentId"] == incident["id"] and a["summary"] for a in handover["analyses"]["examples"]), handover
    measured = next((row for row in (resolved["analysis"].get("episode") or {}).get("metricAssessments", [])
                     if row["itemId"] == item_id), None)
    if measured:
        print("Оценка новой метрики в завершённом разборе:", measured["status"], measured["reason"], flush=True)
    check_repeated_incident(incident, token)
    check_noisy_trigger(token)


def check_trigger_recommendation(token, item_id):
    opener = module_session()
    module = ZABBIX + "/zabbix.php?action=incidentadvisor."
    page = opener.open(module + "coverage", timeout=20).read().decode()
    assert f'data-preview-item="{item_id}"' in page, "в покрытии нет предпросмотра метрики"
    csrf = re.search(r'data-csrf="([^"]+)"', page)[1]
    path = "/api/coverage/items/" + item_id

    last_reason = None

    def preview():
        nonlocal last_reason
        p = json.load(opener.open(module + "api.get&path=" + path + "/trigger-preview", timeout=25))
        reason = p.get("reason")
        if reason and reason != last_reason:
            print("Предпросмотр правила:", reason, flush=True)
            last_reason = reason
        return p if p.get("rule") else None

    # The repeat-incident scenario uses the same database. Enable the new rule after that fault clears.
    def back_to_normal():
        rows = zabbix("history.get", {"history": 0, "itemids": [item_id], "output": ["value"],
                                      "sortfield": "clock", "sortorder": "DESC", "limit": 4}, token)
        return len(rows) == 4 and all(float(row["value"]) == 0 for row in rows)

    wait("после предыдущего сценария снова идут нормальные измерения", back_to_normal, FAULT_SECONDS + 90)
    proposal = wait("есть предложение по завершённому сбою database", preview, 200)
    assert proposal["canCreate"] and proposal["incidents"] >= 1 and proposal["week"]["firings"] >= 1, proposal

    def rules():
        return zabbix("trigger.get", {"itemids": [item_id], "output": ["triggerid", "value", "state"]}, token)

    def confirm(approved):
        body = {"confirmed": approved, "rule": proposal["rule"]}
        form = urllib.parse.urlencode({"_csrf_token": csrf, "path": path + "/create-trigger",
                                       "body": json.dumps(body)}).encode()
        return json.load(opener.open(module + "api.post", form, timeout=25))

    assert not rules(), "предпросмотр создал триггер"
    try:
        confirm(False)
        raise AssertionError("создание без подтверждения прошло")
    except urllib.error.HTTPError as error:
        assert error.code == 400, error.code
    assert not rules()
    trigger_id = confirm(True)["triggerId"]
    created = int(time.time()) + 1

    def healthy_samples():
        return zabbix("history.get", {"history": 0, "itemids": [item_id], "time_from": created,
                                     "output": ["value"], "limit": 4}, token)

    wait("после создания пришли четыре нормальных измерения", lambda: len(healthy_samples()) == 4, 90)
    assert all(float(row["value"]) == 0 for row in healthy_samples())
    assert rules() == [{"triggerid": trigger_id, "value": "0", "state": "0"}]
    assert not zabbix("event.get", {"objectids": [trigger_id], "value": 1, "output": ["eventid"]}, token), \
        "в норме новый триггер создал проблему"
    http("POST", STAND + "/chaos/scenario?target=database",
         {"type": "ERRORS_5XX", "rate": 1.0, "durationSeconds": 60, "scenarioId": "ci-trigger-replay"})
    wait("предложенный триггер сработал на повторном сбое", lambda: rules()[0]["value"] == "1", 90)
    wait("предложенный триггер вернулся в OK после восстановления", lambda: rules()[0]["value"] == "0", 120)


def check_repeated_incident(first, token):
    """Тот же сценарий после восстановления должен сослаться на первый разбор и его решение."""
    import urllib.parse
    first_id = first["id"]
    wait("первый эпизод закрыт и разобран", lambda: (d := advisor(f"/api/incidents/{first_id}"))
         and d["status"] == "RESOLVED" and d["analysisStatus"] == "DONE", 300)
    note = "CI: восстановили соединения database"
    zabbix("event.acknowledge", {"eventids": [str(first["problemEventId"])], "action": 4, "message": note}, token)
    http("POST", ADVISOR + f"/api/incidents/{first_id}/feedback", {"verdict": "CORRECT", "comment": "CI: проверено"},
         {"X-Advisor-Token": UI_TOKEN, "X-Advisor-User": "ci"})
    known = {i["id"] for i in advisor("/api/incidents")}
    http("POST", STAND + "/chaos/scenario?target=database",
         {"type": "ERRORS_5XX", "rate": 1.0, "durationSeconds": FAULT_SECONDS, "scenarioId": "ci-e2e-repeat"})
    opener = module_session()

    def previous():
        for i in advisor("/api/incidents"):
            if i["id"] in known or i["analysisStatus"] != "DONE":
                continue
            card = advisor(f"/api/incidents/{i['id']}")
            if not any("5xx" in problem["triggerName"] for problem in card["problems"]):
                continue
            query = urllib.parse.urlencode({"action": "incidentadvisor.api.get", "path": f"/api/incidents/{i['id']}/similar"})
            with opener.open(ZABBIX + "/zabbix.php?" + query, timeout=20) as response:
                for match in json.load(response):
                    if match["id"] == first_id and any(c["message"] == note for c in match["comments"]):
                        assert match["resolvedAt"] and any(f["comment"] == "CI: проверено" for f in match["feedback"])
                        return True
        return False

    wait("повторный сбой нашёл первый разбор, оценку и комментарий инженера", previous, 420)


if __name__ == "__main__":
    main()
