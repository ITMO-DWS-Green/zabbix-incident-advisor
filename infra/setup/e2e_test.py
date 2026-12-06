"""Сквозная проверка всей цепочки на поднятом compose (с профилем stand):

сбой на test-server → триггеры Zabbix → коннектор → один инцидент на каскад → разбор →
комментарий к проблеме в Zabbix → оповещение с разбором в чат команды (заглушка Telegram) →
разметка сбоя от test-server → отчёт о точности.
"""
import json
import os
import sys
import time
import urllib.parse
import urllib.request

ZABBIX = os.environ.get("ZABBIX_URL", "http://localhost:8070")
ADVISOR = os.environ.get("ADVISOR_URL", "http://localhost:8095")
STAND = os.environ.get("STAND_URL", "http://localhost:8090")
UI_TOKEN = os.environ.get("ADVISOR_UI_TOKEN", "dev-ui-token")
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


def wait(what, check, seconds):
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            result = check()
            if result:
                print(f"OK: {what}")
                return result
        except Exception as e:  # noqa: BLE001 — стенд ещё поднимается
            print(f"  ...{what}: {e}")
        time.sleep(10)
    sys.exit(f"НЕ ДОЖДАЛИСЬ: {what}")


def check_module_page():
    """Входим в веб-интерфейс как человек и открываем страницу модуля и его прокси."""
    import http.cookiejar
    jar = http.cookiejar.CookieJar()
    opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(jar))
    form = urllib.parse.urlencode({"name": "Admin", "password": "zabbix", "enter": "Sign in"}).encode()
    opener.open(ZABBIX + "/index.php", form, timeout=20).read()
    page = opener.open(ZABBIX + "/zabbix.php?action=incidentadvisor.view", timeout=20).read().decode()
    assert 'id="incident-advisor"' in page, "страница модуля не отрисовалась"
    assert "incident-advisor.js" in page, "JS модуля не подключился"
    proxied = json.loads(opener.open(
        ZABBIX + "/zabbix.php?action=incidentadvisor.api.get&path=/api/info", timeout=20).read())
    assert proxied.get("zabbixVersion"), f"прокси модуля не дошёл до сервиса: {proxied}"
    return opener


def log_lines(token, host, since):
    """Строки лог-элемента хоста (агент читает файл сервиса) с момента since."""
    item = zabbix("item.get", {"host": host, "filter": {"value_type": 2}, "output": ["itemid"]}, token)
    assert item, f"у хоста {host} нет лог-элемента"
    rows = zabbix("history.get", {"history": 2, "itemids": [item[0]["itemid"]], "time_from": int(since),
                                  "output": "extend", "limit": 5000}, token)
    return [r["value"] for r in rows]


def main():
    info = wait("сервис видит Zabbix", lambda: (i := advisor("/api/info")).get("zabbixVersion") and i, 300)
    print(f"  {info}")
    frontend = wait("страница модуля и прокси в сервис работают", check_module_page, 120)
    wait("стенд отвечает", lambda: http("GET", STAND + "/chaos/status")["stats"]["requests"] > 0, 300)

    baseline_started = time.time()
    wait("собрано шесть минут здоровой истории для детектора",
         lambda: time.time() - baseline_started >= 360, 400)

    started = time.time()
    http("POST", STAND + "/chaos/scenario?target=database",
         {"type": "ERRORS_5XX", "rate": 1.0, "durationSeconds": FAULT_SECONDS, "scenarioId": "ci-e2e"})
    print("Включён сбой: database отвечает 500 на все запросы")

    def analyzed():
        done = [i for i in advisor("/api/incidents") if i["analysisStatus"] == "DONE"
                and i["startedAt"] and "5xx" in i["triggerName"]]
        return done[0] if done else None

    incident = wait("инцидент разобран", analyzed, 480)
    print(f"  {incident['triggerName']}: источник {incident['topSuspect']}; {incident['summary']}")

    assert incident["topSuspect"] == "database", f"неверный источник каскада: {incident}"
    detail = advisor(f"/api/incidents/{incident['id']}")
    assert any(d["host"] == "database" for d in detail["analysis"]["deviations"]), \
        "детектор не обнаружил отклонение database"

    def cascade_merged():
        problems = advisor(f"/api/incidents/{incident['id']}")["problems"]
        hosts = {h["host"] for p in problems for h in p["hosts"]}
        return len(hosts) >= 2 and problems

    problems = wait("каскад от database — один инцидент из проблем нескольких сервисов", cascade_merged, 120)
    print(f"  проблемы инцидента: {[p['triggerName'] for p in problems]}")
    others = [i["triggerName"] for i in advisor("/api/incidents")
              if i["id"] != incident["id"] and "5xx" in i["triggerName"]]
    if others:
        sys.exit(f"каскад разбит на несколько инцидентов: лишние {others}")

    token = zabbix("user.login", {"username": "Admin", "password": "zabbix"})

    def commented():
        events = zabbix("event.get", {"eventids": [str(incident["problemEventId"])],
                                      "select_acknowledges": "extend"}, token)
        return any(PREFIX in a["message"] for e in events for a in e["acknowledges"])

    wait("разбор записан комментарием к проблеме в Zabbix", commented, 120)

    note = "Проверили ответы database при сбое ci-e2e"
    zabbix("event.acknowledge", {"eventids": [str(incident["problemEventId"])], "action": 4, "message": note}, token)

    def notified():
        """Действие Zabbix по тегу team шлёт комментарий-разбор в чат команды источника, а не во все чаты."""
        try:
            with urllib.request.urlopen(TELEGRAM + "/messages", timeout=20) as resp:
                lines = resp.read().decode()
        except Exception:  # noqa: BLE001 — заглушка ещё не получила сообщение
            return None
        messages = [json.loads(l) for l in lines.splitlines() if l.strip()]
        hits = [m for m in messages if PREFIX in m.get("body", {}).get("text", "")]
        return hits if hits else None

    delivered = wait("разбор пришёл в Telegram-чат команды", notified, 180)
    chats = {m["body"].get("chat_id") for m in delivered}
    if str(SOURCE_TEAM_CHAT) not in {str(c) for c in chats}:
        sys.exit(f"разбор ушёл не в чат команды источника ({SOURCE_TEAM_CHAT}): {chats}")
    print(f"  разбор доставлен в чат команды data ({SOURCE_TEAM_CHAT})")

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
    print(f"  строк с исключением на database: {counts[0]}, с «downstream database» на payments: {counts[1]}")

    remaining = FAULT_SECONDS - (time.time() - started) + 20
    if remaining > 0:
        time.sleep(remaining)
    report = wait("разметка сбоя пришла и учтена в отчёте",
                  lambda: (r := advisor("/api/evaluation?scenarioId=ci-e2e"))["faults"] >= 1 and r, 180)
    print(f"  отчёт: {report}")
    def resolved():
        detail = advisor(f"/api/incidents/{incident['id']}")
        return detail if detail["status"] == "RESOLVED" and detail["analysisStatus"] == "DONE" else None

    closed = wait("все проблемы каскада закрыты, итоговый разбор готов", resolved, 240)
    query = urllib.parse.urlencode({"action": "incidentadvisor.api.get", "path": f"/api/incidents/{closed['id']}/postmortem"})
    with frontend.open(ZABBIX + "/zabbix.php?" + query, timeout=20) as response:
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
    print("ВСЯ ЦЕПОЧКА РАБОТАЕТ")


if __name__ == "__main__":
    main()
