"""Однократная настройка Zabbix для разработки расширения. Только стандартная библиотека Python.

1. Агент мониторит сам Zabbix server (интерфейс → контейнер zabbix-agent2).
2. Токен API для сервиса → файл /secrets/zabbix-api-token (сервис читает его при каждом вызове).
3. Коннекторы: события → сервис; значения элементов с тегом advisor → сервис.
4. Модули incident-advisor и advisordeviations зарегистрированы и включены.
5. Хосты стенда test-server с тегом depends_on (карта связей), метриками, триггерами и лог-элементом
   (агент читает файл, который пишет сервис).
6. Оповещение о разборе в Telegram и VK Teams (FR-08): тег team у хостов, тип оповещения, пользователь на команду
   и действие, которое при комментарии к проблеме шлёт разбор в чат ответственной команды.

Повторный запуск безопасен: существующее не дублируется, токен пересоздаётся.
"""
import json
import os
import re
import secrets
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

URL = os.environ.get("ZABBIX_URL", "http://localhost:8070").rstrip("/") + "/api_jsonrpc.php"
USER = os.environ.get("ZABBIX_USER", "Admin")
PASSWORD = os.environ.get("ZABBIX_PASSWORD", "zabbix")
ADVISOR_URL = os.environ.get("ADVISOR_URL", "http://advisor:8080").rstrip("/")
CONNECTOR_TOKEN = os.environ.get("ADVISOR_CONNECTOR_TOKEN", "dev-connector-token")
TOKEN_FILE = os.environ.get("TOKEN_FILE", "/secrets/zabbix-api-token")
RETENTION_TOKEN_FILE = os.environ.get("RETENTION_TOKEN_FILE")
STAND_URL = os.environ.get("STAND_URL_PATTERN", "http://{service}:8080")
STAND_LOG_DIR = os.environ.get("STAND_LOG_DIR", "/var/log/stand")  # общий том сервисов стенда и zabbix-agent2
# Оповещение в Telegram (FR-08). Токен бота в репозитории не хранится — только в окружении.
# Без токена стенд поднимается как раньше, тип оповещения создаётся выключенным.
STUB_URL = "http://telegram-stub:8080/bot"
TELEGRAM_API_URL = os.environ.get("TELEGRAM_API_URL", "https://api.telegram.org/bot").rstrip("/")
STUB = TELEGRAM_API_URL == STUB_URL
TELEGRAM_TOKEN = "stand-stub-token" if STUB else os.environ.get("TELEGRAM_BOT_TOKEN", "").strip()
PUBLIC_URL = os.environ.get("ZABBIX_PUBLIC_URL", "http://localhost:8070").rstrip("/")
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
VK_STUB_URL = "http://telegram-stub:8080/vkteams/bot/v1"
VK_URL = os.environ.get("VK_TEAMS_API_URL", "").rstrip("/")
VK_STUB = VK_URL == VK_STUB_URL
VK_TOKEN = "stand-stub-token" if VK_STUB else os.environ.get("VK_TEAMS_BOT_TOKEN", "").strip()

# Стенд test-server: кто кого вызывает (совпадает с compose.yaml репозитория test-server).
STAND = {
    "gateway": ["orders"],
    "orders": ["payments", "database"],
    "payments": ["database"],
    "database": [],
}

# Справочник «сервис — команда» (D-006): тег team у хоста. Одной команде — один групповой чат.
TEAMS = {
    "gateway": "platform",
    "orders": "orders",
    "payments": "payments",
    "database": "data",
}

HTTP_AGENT, DEPENDENT, ZABBIX_ACTIVE, TRAPPER = 19, 18, 7, 2
FLOAT, CHAR, LOG, UNSIGNED, TEXT = 0, 1, 2, 3, 4
SIGNATURE_KEY = "advisor.log.new_signatures_5m"
MULTIPLIER, PER_SECOND, JSONPATH, JAVASCRIPT, PROMETHEUS = 1, 10, 12, 21, 22
ANOMALY_KEY = "advisor.anomaly.score"
MODEL_TAGS = [{"tag": "advisor", "value": "stream"}, {"tag": "advisor.model", "value": "service"}]
BEARER = 5
EVENTS, ITEM_VALUES = 1, 0
TAG_EXISTS = 12  # connector.create
ITEM_TAG_EXISTS, ITEM_TAG_ABSENT = 4, 5  # item.get
BASELINE_TAG = "advisor.derived"
MEDIA_TYPE_WEBHOOK = 4
EVENT_SOURCE_TRIGGERS = 0
CONDITION_TYPE_EVENT_TAG = 25
CONDITION_TYPE_EVENT_TAG_VALUE = 26
CONDITION_OPERATOR_EQUAL = 0
# Условие «значение тега события»: имя тега — в value2, значение — в value (иначе API вернёт ошибку).
EVENT_TAG_NAME = "team"
OPERATION_TYPE_MESSAGE = 0
PERM_READ = 2

token = None
request_id = 0


def call(method, params):
    global request_id
    request_id += 1
    body = json.dumps({"jsonrpc": "2.0", "method": method, "params": params, "id": request_id}).encode()
    headers = {"Content-Type": "application/json-rpc"}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    with urllib.request.urlopen(urllib.request.Request(URL, data=body, headers=headers), timeout=20) as resp:
        answer = json.load(resp)
    if "error" in answer:
        raise RuntimeError(f"{method}: {answer['error'].get('data') or answer['error']}")
    return answer["result"]


def wait_for_api():
    for attempt in range(90):
        try:
            print(f"Zabbix API {call('apiinfo.version', {})}")
            return
        except (urllib.error.URLError, ConnectionError, RuntimeError, TimeoutError) as e:
            print(f"Жду API ({attempt + 1}/90): {e}")
            time.sleep(5)
    sys.exit("Zabbix API так и не поднялся")


def point_server_host_to_agent():
    hosts = call("host.get", {"filter": {"host": ["Zabbix server"]}, "selectInterfaces": ["interfaceid", "dns", "useip"]})
    for iface in hosts[0]["interfaces"] if hosts else []:
        if not (iface["useip"] == "0" and iface["dns"] == "zabbix-agent2"):
            call("hostinterface.update", {"interfaceid": iface["interfaceid"], "useip": 0, "dns": "zabbix-agent2", "ip": ""})
    print("Zabbix server опрашивает zabbix-agent2")


def issue_service_token():
    userid = call("user.get", {"filter": {"username": [USER]}, "output": ["userid"]})[0]["userid"]
    old = call("token.get", {"filter": {"name": ["incident-advisor"]}, "output": ["tokenid"]})
    if old:
        call("token.delete", [t["tokenid"] for t in old])
    tokenid = call("token.create", {"name": "incident-advisor", "userid": userid,
                                    "description": "Токен Java-сервиса, создан setup.py"})["tokenids"][0]
    value = call("token.generate", [tokenid])[0]["token"]
    os.makedirs(os.path.dirname(TOKEN_FILE), exist_ok=True)
    with open(TOKEN_FILE, "w") as f:
        f.write(value)
    print(f"Токен API для сервиса записан в {TOKEN_FILE}")


def ensure_connector(name, data_type, path, tags=None):
    if call("connector.get", {"filter": {"name": [name]}}):
        print(f"Коннектор «{name}» уже есть")
        return
    params = {"name": name, "data_type": data_type, "url": ADVISOR_URL + path, "authtype": BEARER,
              "token": CONNECTOR_TOKEN, "timeout": "5s", "max_attempts": 3, "status": 1,
              "description": "Поток для incident-advisor"}
    if tags:
        params["tags"] = tags
    call("connector.create", params)
    print(f"Коннектор «{name}» → {ADVISOR_URL + path}")


def ensure_module(module_id):
    if call("module.get", {"filter": {"id": [module_id]}}):
        print(f"Модуль {module_id} уже зарегистрирован")
        return
    call("module.create", {"id": module_id, "relative_path": f"modules/{module_id}", "status": 1})
    print(f"Модуль {module_id} включён")


def ensure_group(name):
    groups = call("hostgroup.get", {"filter": {"name": [name]}})
    return groups[0]["groupid"] if groups else call("hostgroup.create", {"name": name})["groupids"][0]


def ratio(field):
    return f"var s = JSON.parse(value).stats; return s.requests > 0 ? s.{field} / s.requests : 0;"


def ensure_log_item(hostid, service):
    """Активная проверка агента: имя хоста в Zabbix = Hostname агента (compose.yaml). 100 строк/с — запас на поток ошибок."""
    key = f"log[{STAND_LOG_DIR}/{service}.log,,,100]"
    tags = [{"tag": "component", "value": "logs"}, {"tag": "advisor", "value": "stream"}]
    existing = call("item.get", {"hostids": [hostid], "filter": {"key_": [key]}, "output": ["itemid"],
                                 "selectTags": ["tag", "value"]})
    if existing:
        current = existing[0]["tags"]
        missing = [tag for tag in tags if tag not in current]
        if missing:
            call("item.update", {"itemid": existing[0]["itemid"], "tags": current + missing})
        return
    call("item.create", {
        "hostid": hostid, "name": "Лог сервиса", "key_": key, "type": ZABBIX_ACTIVE, "value_type": LOG,
        "delay": "1s", "history": "1d", "tags": tags,
    })
    print(f"Хост {service}: лог-элемент {key}")


def ensure_signature_monitor(hostid, service):
    if not call("item.get", {"hostids": [hostid], "filter": {"key_": [SIGNATURE_KEY]}, "output": ["itemid"]}):
        call("item.create", {
            "hostid": hostid, "name": "Новых сигнатур ERROR за 5 минут", "key_": SIGNATURE_KEY,
            "type": TRAPPER, "value_type": UNSIGNED, "history": "7d", "trapper_hosts": "zabbix-web,advisor",
        })
    description = f"{service}: новые типы ошибок в логах"
    if not call("trigger.get", {"hostids": [hostid], "filter": {"description": [description]},
                                "output": ["triggerid"]}):
        call("trigger.create", {
            "description": description, "expression": f"last(/{service}/{SIGNATURE_KEY})>0", "priority": 2,
            "tags": [{"tag": "service", "value": service}, {"tag": "metric", "value": SIGNATURE_KEY}],
        })


def preprocessing(kind, params):
    return {"type": kind, "params": params, "error_handler": 0, "error_handler_params": ""}


def ensure_item(hostid, items, key, name, kind, value_type, **params):
    existing = items.get(key)
    if existing:
        tags = existing["tags"]
        missing = [tag for tag in params.get("tags", []) if tag not in tags]
        if missing:
            call("item.update", {"itemid": existing["itemid"], "tags": tags + missing})
        return existing["itemid"]
    return call("item.create", {"hostid": hostid, "name": name, "key_": key, "type": kind,
                                "value_type": value_type, **params})["itemids"][0]


def ensure_advisor_monitoring():
    with open(os.path.join(os.path.dirname(__file__), "advisor-template.json"), encoding="utf-8") as file:
        source = file.read()
    name = json.loads(source)["zabbix_export"]["templates"][0]["template"]
    call("configuration.import", {
        "format": "json", "source": source,
        "rules": {
            "template_groups": {"createMissing": True},
            "templates": {"createMissing": True, "updateExisting": True},
            "items": {"createMissing": True, "updateExisting": True},
            "triggers": {"createMissing": True, "updateExisting": True},
        },
    })
    template = call("template.get", {"filter": {"host": name}, "output": ["templateid"]})[0]
    host = "incident-advisor"
    url_macro = {"macro": "{$ADVISOR.URL}", "value": ADVISOR_URL}
    hosts = call("host.get", {"filter": {"host": host}, "output": ["hostid"],
                              "selectParentTemplates": ["templateid"], "selectMacros": ["macro"]})
    if not hosts:
        call("host.create", {"host": host, "groups": [{"groupid": ensure_group("Incident Advisor")}],
                             "templates": [template], "macros": [url_macro]})
        return

    existing = hosts[0]
    if not any(m["macro"] == url_macro["macro"] for m in existing["macros"]):
        call("usermacro.create", {"hostid": existing["hostid"], **url_macro})
    if template not in existing["parentTemplates"]:
        call("host.massadd", {"hosts": [{"hostid": existing["hostid"]}], "templates": [template]})


def create_stand_host(service, deps, groupid):
    existing = call("host.get", {"filter": {"host": [service]}, "output": ["hostid"]})
    if existing:
        hostid = existing[0]["hostid"]
        ensure_stand_tags(hostid, service, deps)
    else:
        tags = [{"tag": "stand", "value": "test-server"}, {"tag": "team", "value": TEAMS[service]}]
        if deps:
            tags.append({"tag": "depends_on", "value": ",".join(deps)})
        hostid = call("host.create", {"host": service, "groups": [{"groupid": groupid}], "tags": tags})["hostids"][0]
    base = STAND_URL.format(service=service)
    items = {i["key_"]: i for i in call("item.get", {"hostids": [hostid], "output": ["itemid", "key_"],
                                                    "selectTags": ["tag", "value"]})}
    ensure_item(hostid, items, "testserver.health", "Здоровье", HTTP_AGENT, CHAR,
                url=f"{base}/actuator/health", status_codes="200,503", delay="10s", timeout="3s",
                preprocessing=[preprocessing(JSONPATH, "$.status")])
    status = ensure_item(hostid, items, "testserver.status", "Статус test-server (JSON)", HTTP_AGENT, TEXT,
                         url=f"{base}/chaos/status", delay="5s", timeout="3s", history="1d")
    for name, key, units, metric_kind, kind, expr in [
        ("Запросов в секунду", "testserver.rps", "rps", "demand", JSONPATH, "$.stats.requests"),
        ("Доля 5xx", "testserver.error_rate", "", "error_fraction", JAVASCRIPT, ratio("serverErrors")),
        ("Доля 4xx", "testserver.client_error_rate", "", "error_fraction", JAVASCRIPT, ratio("clientErrors")),
        ("Средняя задержка", "testserver.latency", "ms", "latency", JSONPATH, "$.stats.avgLatencyMs"),
        ("Процесс запущен за последние 30 с", "testserver.recent_start", "", "recent_start", JAVASCRIPT,
         "return Number(JSON.parse(value).uptimeSeconds < 30);"),
    ]:
        ensure_item(hostid, items, key, name, DEPENDENT, FLOAT, master_itemid=status, units=units,
                    tags=MODEL_TAGS + ([{"tag": "advisor.metric", "value": metric_kind}] if metric_kind else []),
                    preprocessing=[preprocessing(kind, expr)])

    prometheus = ensure_item(hostid, items, "testserver.prometheus", "Метрики процесса", HTTP_AGENT, TEXT,
                             url=f"{base}/actuator/prometheus", delay="5s", timeout="3s", history="0")
    for name, key, units, metric_kind, pattern, transforms in [
        ("Загрузка CPU процесса", "testserver.cpu", "cores", "cpu", "process_cpu_time_ns_total\nvalue\n",
         [preprocessing(PER_SECOND, ""), preprocessing(MULTIPLIER, "0.000000001")]),
        ("Использовано памяти в куче JVM", "testserver.heap", "B", "heap", 'jvm_memory_used_bytes{area="heap"}\nfunction\nsum', []),
        ("Ошибок в логе в секунду", "testserver.log_errors", "eps", None, 'logback_events_total{level="error"}\nvalue\n',
         [preprocessing(PER_SECOND, "")]),
    ]:
        ensure_item(hostid, items, key, name, DEPENDENT, FLOAT, master_itemid=prometheus, units=units,
                    tags=MODEL_TAGS + ([{"tag": "advisor.metric", "value": metric_kind}] if metric_kind else []),
                    preprocessing=[preprocessing(PROMETHEUS, pattern)] + transforms)

    score = ensure_item(hostid, items, ANOMALY_KEY, "Аномальность сервиса", TRAPPER, FLOAT, history="7d",
                        tags=[{"tag": "advisor.output", "value": "anomaly"}])
    graph = "Аномальность сервиса"
    if not call("graph.get", {"hostids": [hostid], "filter": {"name": [graph]}, "output": ["graphid"]}):
        call("graph.create", {"name": graph, "width": 900, "height": 200,
                              "gitems": [{"itemid": score, "color": "2962A3"}]})
    triggers = [
        (f"{service}: сервис недоступен", f'last(/{service}/testserver.health)<>"UP"', 4, "down"),
        (f"{service}: нет ответа больше минуты", f"nodata(/{service}/testserver.health,1m)=1", 4, "no_data"),
        (f"{service}: доля 5xx выше 10%", f"avg(/{service}/testserver.error_rate,1m)>0.1", 3, "server_errors"),
        (f"{service}: доля 4xx выше 20%", f"avg(/{service}/testserver.client_error_rate,1m)>0.2", 2, "client_errors"),
        (f"{service}: задержка выше 1 с", f"avg(/{service}/testserver.latency,1m)>1000", 2, "latency"),
        (f"{service}: аномальное сочетание метрик", f"min(/{service}/{ANOMALY_KEY},#2)>4", 2, "anomaly"),
    ]
    present = {t["description"]: t["triggerid"] for t in call("trigger.get", {"hostids": [hostid],
                                                                              "output": ["description", "triggerid"]})}
    missing = [{"description": d, "expression": e, "priority": p, "tags": [{"tag": "service", "value": service}, {"tag": "advisor.signal", "value": signal}]}
               for d, e, p, signal in triggers if d not in present]
    heap_growth = f"{service}: устойчивый рост занятой кучи JVM"
    heap = f"/{service}/testserver.heap"
    # Compare the floor across several scrapes to the prior high-water mark to reject GC sawteeth.
    prior = f"max({heap},1m:now-30s)"
    heap_trigger = {
        "description": heap_growth, "priority": 2,
        "expression": (f"count({heap},1m:now-30s)>=9 and count({heap},20s)>=4 and {prior}>0 "
                       f"and min({heap},20s)>1.35*{prior}"),
        # A flat but still elevated heap must not recover merely because the reference caught up.
        "recovery_mode": 1, "recovery_expression": (f"count({heap},20s)>=4 and max({heap},20s)<1.10*{prior} "
                                                   f"and max({heap},20s)<0.90*max({heap},2m:now-20s)"),
        "tags": [{"tag": "service", "value": service}, {"tag": "advisor.signal", "value": "heap_growth"},
                 {"tag": "metric", "value": "testserver.heap"}],
    }
    if heap_growth in present:
        call("trigger.update", {"triggerid": present[heap_growth], "expression": heap_trigger["expression"],
                                "recovery_mode": 1, "recovery_expression": heap_trigger["recovery_expression"]})
    else:
        missing.append(heap_trigger)
    if missing:
        call("trigger.create", missing)
    ensure_log_item(hostid, service)
    ensure_signature_monitor(hostid, service)
    print(f"Хост {service} → {base}, зависит от: {', '.join(deps) or '—'}")


def ensure_metric_trapper(source, kind, label):
    hostid = source["hostid"]
    key = f"advisor.{kind}[{source['itemid']}]"
    fields = {"name": f"{label} · {source['name']}"[:255], "units": source["units"]}
    found = call("item.get", {"hostids": [hostid], "filter": {"key_": key}, "selectTags": ["tag"],
                              "output": ["itemid", "type", "value_type", "name", "units"]})
    if found:
        row = found[0]
        if (int(row["type"]) != TRAPPER or int(row["value_type"]) != FLOAT
                or not any(tag["tag"] == BASELINE_TAG for tag in row["tags"])):
            raise RuntimeError(f"Ключ {key} на хосте {hostid} занят другим элементом")
        if any(row[k] != v for k, v in fields.items()):
            call("item.update", {"itemid": row["itemid"], **fields})
        return row["itemid"]
    return call("item.create", {"hostid": hostid, "key_": key, "type": TRAPPER, "value_type": FLOAT,
                                "tags": [{"tag": BASELINE_TAG, "value": "baseline"}], **fields})["itemids"][0]


def ensure_metric_graphs():
    """Парные трапперы и график на хосте каждой числовой метрики с тегом advisor, включая существующие хосты."""
    sources = call("item.get", {
        "monitored": True, "filter": {"value_type": [FLOAT, UNSIGNED]},
        "tags": [{"tag": "advisor", "operator": ITEM_TAG_EXISTS}, {"tag": BASELINE_TAG, "operator": ITEM_TAG_ABSENT}],
        "output": ["itemid", "hostid", "name", "units"],
    })
    for source in sources:
        itemid = source["itemid"]
        norm = ensure_metric_trapper(source, "norm", "Норма")
        ensure_metric_trapper(source, "deviation", "Отклонение")
        graphs = call("graph.get", {"itemids": [norm], "output": ["graphid"], "selectGraphItems": ["itemid"]})
        if not any(any(line["itemid"] == itemid for line in graph["gitems"]) for graph in graphs):
            call("graph.create", {
                "name": f"Advisor #{itemid} · {source['name']}"[:128], "width": 900, "height": 240,
                "gitems": [{"itemid": itemid, "color": "2774A4", "sortorder": 0},
                           {"itemid": norm, "color": "DF7800", "sortorder": 1}],
            })


def ensure_stand_tags(hostid, service, deps):
    """Синхронизировать depends_on со схемой стенда, сохранив теги других настроек."""
    existing = call("host.get", {"hostids": [hostid], "selectTags": ["tag", "value"]})[0]["tags"]
    tags = [t for t in existing if t["tag"] != "depends_on"]
    if not any(t["tag"] == "team" for t in tags):
        tags.append({"tag": "team", "value": TEAMS[service]})
    if deps:
        tags.append({"tag": "depends_on", "value": ",".join(deps)})
    if sorted((t["tag"], t["value"]) for t in tags) != sorted((t["tag"], t["value"]) for t in existing):
        call("host.update", {"hostid": hostid, "tags": tags})
        print(f"Хост {service}: обновлены теги стенда")


def notification_parameters(chats, api_url, api_token):
    return [
        {"name": "api_token", "value": api_token or "<нет токена>"},
        {"name": "api_chat_id", "value": "{ALERT.SENDTO}"},
        {"name": "api_url", "value": api_url},
        {"name": "event_id", "value": "{EVENT.ID}"},
        {"name": "trigger_id", "value": "{TRIGGER.ID}"},
        {"name": "public_url", "value": PUBLIC_URL},
        {"name": "routes", "value": json.dumps({host: chats[team] for host, team in TEAMS.items()})},
        {"name": "alert_message", "value": "{ALERT.MESSAGE}"},
    ]


def ensure_mediatype(name, script_file, chats, api_url, api_token):
    with open(os.path.join(SCRIPT_DIR, "notification.js"), encoding="utf-8") as fh:
        script = fh.read()
    with open(os.path.join(SCRIPT_DIR, script_file), encoding="utf-8") as fh:
        script += "\n" + fh.read()
    params = {"status": 0 if api_token else 1, "script": script,
              "parameters": notification_parameters(chats, api_url, api_token)}
    found = call("mediatype.get", {"filter": {"name": [name]}, "output": ["mediatypeid"]})
    if found:
        mediatypeid = found[0]["mediatypeid"]
        call("mediatype.update", {"mediatypeid": mediatypeid, **params})
    else:
        mediatypeid = call("mediatype.create", {
            "name": name, "type": MEDIA_TYPE_WEBHOOK, "timeout": "10s", "process_tags": 0, **params,
        })["mediatypeids"][0]
    print(f"Тип оповещения {name} " + ("включён" if api_token else "выключен без токена"))
    return mediatypeid


def parse_chat_ids():
    if STUB or not TELEGRAM_TOKEN:
        return {"platform": "-1001", "orders": "-1002", "payments": "-1003", "data": "-1004"}
    if TELEGRAM_API_URL != "https://api.telegram.org/bot":
        raise ValueError("Неизвестный TELEGRAM_API_URL")
    return parse_groups("TELEGRAM_CHAT_IDS", r"-[1-9][0-9]*")


def vk_chats():
    if VK_STUB or not VK_TOKEN:
        return {team: f"{team}@chat.agent" for team in TEAMS.values()}
    if not re.fullmatch(r"https://[a-zA-Z0-9.-]+(?::[0-9]+)?(?:/[a-zA-Z0-9_-]+)*", VK_URL):
        raise ValueError("VK_TEAMS_API_URL: нужен базовый HTTPS-адрес Bot API")
    return parse_groups("VK_TEAMS_CHAT_IDS", r"[a-zA-Z0-9_.-]+@chat\.agent")


def parse_groups(variable, pattern):
    chats = {}
    for pair in os.environ.get(variable, "").split(","):
        team, _, chat = pair.strip().partition(":")
        if (team not in TEAMS.values() or team in chats or not re.fullmatch(pattern, chat)
                or chat in chats.values()):
            raise ValueError(f"{variable}: нужны разные групповые чаты для каждой команды")
        chats[team] = chat
    if set(chats) != set(TEAMS.values()):
        raise ValueError(f"{variable}: укажите platform, orders, payments, data")
    return chats


def ensure_team_user(team, chat_id, mediatypeid, usrgrpid, roleid, prefix="team"):
    """Технические учётные записи team-* управляются стендом."""
    username = f"{prefix}-{team}"
    found = call("user.get", {"filter": {"username": [username]}, "output": ["userid"]})
    media = {"mediatypeid": mediatypeid, "sendto": [chat_id], "active": 0,
             "severity": 63, "period": "1-7,00:00-24:00"}
    if found:
        userid = found[0]["userid"]
        call("user.update", {"userid": userid, "medias": [media]})
        return userid
    userid = call("user.create", {
        "username": username, "passwd": os.urandom(18).hex(), "roleid": roleid,
        "usrgrps": [{"usrgrpid": usrgrpid}],
        "medias": [media],
    })["userids"][0]
    print(f"Команда {team}: пользователь {username}")
    return userid


def ensure_notification_action(team, userid, mediatypeid, channel=""):
    """Действие по тегу team: комментарий к проблеме (наш разбор) уходит в чат этой команды.

    Оповещения о самой проблеме нет — только операция обновления, чтобы в чат попадал разбор,
    а не голый алерт. Текст — комментарий как есть ({EVENT.UPDATE.MESSAGE}), без шаблона типа оповещения.
    """
    name = f"incident-advisor: разбор → {channel}{team}"
    if call("action.get", {"filter": {"name": [name]}}):
        print(f"Действие «{name}» уже есть")
        return
    call("action.create", {
        "name": name, "eventsource": EVENT_SOURCE_TRIGGERS, "status": 0,
        "pause_suppressed": 0, "notify_if_canceled": 1,
        "filter": {"evaltype": 0, "conditions": [
            {"conditiontype": CONDITION_TYPE_EVENT_TAG, "operator": CONDITION_OPERATOR_EQUAL, "value": EVENT_TAG_NAME},
            {"conditiontype": CONDITION_TYPE_EVENT_TAG_VALUE, "operator": CONDITION_OPERATOR_EQUAL,
             "value": team, "value2": EVENT_TAG_NAME},
        ]},
        "update_operations": [{
            "operationtype": OPERATION_TYPE_MESSAGE,
            "opmessage_usr": [{"userid": userid}],
            "opmessage": {"default_msg": 0, "mediatypeid": mediatypeid,
                          "subject": "{EVENT.NAME}", "message": "{EVENT.UPDATE.MESSAGE}"},
        }],
    })
    print(f"Действие «{name}»: комментарий к проблеме → чат команды")


def ensure_notifications(chats, vk):
    telegram_id = ensure_mediatype("Telegram", "telegram_webhook.js", chats, TELEGRAM_API_URL, TELEGRAM_TOKEN)
    vk_id = ensure_mediatype("incident-advisor: VK Teams", "vk_teams_webhook.js", vk, VK_URL, VK_TOKEN)
    roleid = call("role.get", {"filter": {"name": ["User role"]}, "output": ["roleid"]})[0]["roleid"]
    groupid = ensure_group("test-server")
    found = call("usergroup.get", {"filter": {"name": ["incident-advisor: команды"]}})
    if found:
        usrgrpid = found[0]["usrgrpid"]
    else:
        usrgrpid = call("usergroup.create", {
            "name": "incident-advisor: команды",
            "hostgroup_rights": [{"id": groupid, "permission": PERM_READ}],
        })["usrgrpids"][0]
        print("Группа пользователей «incident-advisor: команды» — чтение хостов стенда")
    for team in sorted(set(TEAMS.values())):
        userid = ensure_team_user(team, chats[team], telegram_id, usrgrpid, roleid)
        ensure_notification_action(team, userid, telegram_id)
        vk_user = ensure_team_user(team, vk[team], vk_id, usrgrpid, roleid, "team-vk")
        ensure_notification_action(team, vk_user, vk_id, "VK Teams → ")


def validate_notification_access():
    if (STUB or not TELEGRAM_TOKEN) and (VK_STUB or not VK_TOKEN):
        return
    url = urllib.parse.urlsplit(PUBLIC_URL)
    if (url.scheme not in ("http", "https") or not url.hostname or url.username is not None
            or url.query or url.fragment):
        raise ValueError("ZABBIX_PUBLIC_URL: нужен адрес интерфейса без учётных данных, запроса и фрагмента")
    if url.hostname not in ("localhost", "127.0.0.1", "::1"):
        if url.scheme != "https":
            raise ValueError("Для удалённого доступа к Zabbix нужен HTTPS")
        if not PASSWORD or PASSWORD == "zabbix":
            raise ValueError("Смените пароль в Zabbix и укажите новый ZABBIX_PASSWORD в .env")


def main():
    global token
    validate_notification_access()
    chats, vk = parse_chat_ids(), vk_chats()
    for path in (RETENTION_TOKEN_FILE, os.environ.get("TRIGGER_TUNING_TOKEN_FILE")):
        if not path:
            continue
        try:
            with open(path, "x", encoding="ascii") as f:
                f.write(secrets.token_urlsafe(32))
        except FileExistsError:
            pass
    wait_for_api()
    token = call("user.login", {"username": USER, "password": PASSWORD})
    point_server_host_to_agent()
    issue_service_token()
    ensure_connector("incident-advisor: события", EVENTS, "/zabbix/connector/events")
    ensure_connector("incident-advisor: значения", ITEM_VALUES, "/zabbix/connector/values",
                     tags=[{"tag": "advisor", "operator": TAG_EXISTS, "value": ""}])
    ensure_module("incident-advisor")
    ensure_module("advisordeviations")
    ensure_advisor_monitoring()
    ensure_notifications(chats, vk)
    if os.environ.get("STAND_HOSTS", "1") == "1":
        groupid = ensure_group("test-server")
        for service, deps in STAND.items():
            create_stand_host(service, deps, groupid)
    ensure_metric_graphs()
    print("Готово: Monitoring → Incident advisor")


if __name__ == "__main__":
    main()
