package ru.itmo.advisor.zabbix;

import com.fasterxml.jackson.core.type.TypeReference;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.function.Function;
import ru.itmo.advisor.zabbix.model.Event;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Problem;
import ru.itmo.advisor.zabbix.model.ProblemUpdate;
import ru.itmo.advisor.zabbix.model.ProblemPeriod;
import ru.itmo.advisor.zabbix.model.PushResult;
import ru.itmo.advisor.zabbix.model.PushValue;
import ru.itmo.advisor.zabbix.model.Trend;
import ru.itmo.advisor.zabbix.model.Trigger;
import ru.itmo.advisor.zabbix.model.TriggerEvent;
import ru.itmo.advisor.zabbix.model.TriggerRule;
import ru.itmo.advisor.zabbix.model.TriggerDefinition;
import ru.itmo.advisor.zabbix.model.ValueType;

/**
 * Типизированные методы Zabbix API 7.0, которые нужны расширению.
 * Для всего остального — {@link #rpc()} и любой метод из справочника API.
 */
public class ZabbixApi {

    public static final int COMMENT_LIMIT = 2000;

    private static final List<String> HOST_REF = List.of("hostid", "host", "name");

    private final ZabbixRpc rpc;

    public ZabbixApi(ZabbixRpc rpc) {
        this.rpc = rpc;
    }

    public static ZabbixApi create(String baseUrl, TokenProvider tokens) {
        return new ZabbixApi(new ZabbixRpc(baseUrl, tokens, Duration.ofSeconds(30)));
    }

    public ZabbixRpc rpc() {
        return rpc;
    }

    /** Версия API. Работает без токена — удобно для проверки доступности. */
    public String version() {
        return rpc.callAnonymous("apiinfo.version", Map.of()).asText();
    }

    // ---------- конфигурация ----------

    /** Все наблюдаемые хосты с тегами и группами. */
    public List<Host> hosts() {
        var params = hostParams();
        params.put("selectInterfaces", List.of("ip", "dns"));
        return rpc.call("host.get", params, new TypeReference<>() { });
    }

    public List<Host> hostsByName(Collection<String> names) {
        Map<String, Object> p = hostParams();
        p.put("filter", Map.of("host", names));
        return rpc.call("host.get", p, new TypeReference<>() { });
    }

    /** Хосты из области видимости пользователя, доступные также сервису. */
    public List<HostRef> monitoredHosts(Collection<String> hostIds) {
        return rpc.call("host.get", Map.of("hostids", hostIds, "monitored_hosts", true, "output", HOST_REF),
                new TypeReference<>() { });
    }

    /** Для проверки покрытия нужны свойства элементов, без последних значений и истории. */
    public List<Item> coverageItems(Collection<String> hostIds) {
        return rpc.call("item.get", Map.of("hostids", hostIds, "monitored", true, "webitems", true,
                "output", List.of("itemid", "hostid", "name", "key_", "value_type", "state"),
                "selectTags", List.of("tag", "value")), new TypeReference<>() { });
    }

    public Optional<Item> monitoredItem(String itemId) {
        List<Item> items = rpc.call("item.get", Map.of("itemids", List.of(itemId), "monitored", true, "webitems", true,
                "output", List.of("itemid", "hostid", "name", "key_", "value_type", "state"),
                "selectHosts", HOST_REF), new TypeReference<>() { });
        return items.stream().findFirst();
    }

    public boolean hasMonitoredTrigger(String itemId) {
        return !rpc.call("trigger.get", Map.of("itemids", List.of(itemId), "monitored", true,
                "output", List.of("triggerid"), "limit", 1), new TypeReference<List<Trigger>>() { }).isEmpty();
    }

    /** ID элементов из действующих триггеров, включая выражения с несколькими элементами. */
    public Set<String> monitoredTriggerItemIds(Collection<String> hostIds) {
        record ItemRef(String itemid) { }
        record TriggerItems(List<ItemRef> items) { }
        var triggers = rpc.call("trigger.get", Map.of("hostids", hostIds, "monitored", true,
                "output", List.of("triggerid"), "selectItems", List.of("itemid")),
                new TypeReference<List<TriggerItems>>() { });
        return triggers.stream().flatMap(t -> t.items().stream()).map(ItemRef::itemid).collect(Collectors.toSet());
    }

    /** Элементы данных хостов с тегами. */
    public List<Item> items(Collection<String> hostIds) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", List.of("itemid", "hostid", "name", "key_", "value_type", "units",
                "lastvalue", "lastclock", "status", "state"));
        p.put("hostids", hostIds);
        p.put("monitored", true);
        p.put("selectTags", "extend");
        p.put("selectHosts", HOST_REF);
        return rpc.call("item.get", p, new TypeReference<>() { });
    }

    /** Числовые элементы активных хостов с указанным тегом независимо от его значения. */
    public List<Item> taggedNumericItems(String tag) {
        var params = Map.of("monitored", true, "output", List.of("itemid", "hostid", "key_", "value_type"),
                "filter", Map.of("value_type", List.of(ValueType.FLOAT.code(), ValueType.UNSIGNED.code())),
                "tags", List.of(Map.of("tag", tag, "operator", 4)), "selectTags", "extend");
        return rpc.call("item.get", params, new TypeReference<>() { });
    }

    /** Ограниченный каталог источников логов для первичного обнаружения связей. */
    public List<Item> graphLogItems(Collection<String> hostIds, boolean taggedText, int limit) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("hostids", hostIds);
        p.put("output", List.of("itemid", "hostid", "value_type"));
        p.put("monitored", true);
        p.put("filter", Map.of("value_type", taggedText ? List.of(ValueType.CHAR.code(), ValueType.TEXT.code())
                : List.of(ValueType.LOG.code())));
        if (taggedText) {
            p.put("tags", List.of(Map.of("tag", "component", "value", "logs", "operator", 1)));
        }
        p.put("sortfield", "itemid");
        p.put("limit", limit);
        return rpc.call("item.get", p, new TypeReference<>() { });
    }

    /** Триггеры хостов с раскрытыми выражениями. */
    public List<Trigger> triggers(Collection<String> hostIds) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", List.of("triggerid", "description", "expression", "priority", "value", "status"));
        p.put("hostids", hostIds);
        p.put("expandExpression", true);
        p.put("selectTags", "extend");
        p.put("selectHosts", HOST_REF);
        return rpc.call("trigger.get", p, new TypeReference<>() { });
    }

    public List<TriggerRule> triggerRules(Collection<String> ids) {
        return rpc.call("trigger.get", Map.of(
                "triggerids", ids, "output", List.of("triggerid", "description", "expression", "templateid",
                        "flags", "status", "recovery_mode"),
                "selectFunctions", "extend", "selectItems", List.of("itemid", "hostid", "key_", "value_type"),
                "selectHosts", HOST_REF), new TypeReference<>() { });
    }

    /** Страница срабатываний. eventid_from включителен, несколько событий могут иметь один clock. */
    public List<TriggerEvent> triggerProblems(Instant from, Instant till, String firstId, int limit, String triggerId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("source", 0);
        params.put("object", 0);
        params.put("value", 1);
        params.put("time_from", from.getEpochSecond());
        params.put("time_till", till.getEpochSecond());
        params.put("eventid_from", firstId);
        params.put("sortfield", "eventid");
        params.put("sortorder", "ASC");
        params.put("limit", limit);
        params.put("output", List.of("eventid", "objectid", "clock", "ns", "r_eventid"));
        if (triggerId != null) {
            params.put("objectids", List.of(triggerId));
        }
        return rpc.call("event.get", params, new TypeReference<>() { });
    }

    public List<TriggerEvent> triggerRecoveries(Collection<String> eventIds) {
        return rpc.call("event.get", Map.of("source", 0, "object", 0, "value", 0, "eventids", eventIds,
                "output", List.of("eventid", "objectid", "clock", "ns", "userid", "correlationid", "c_eventid")),
                new TypeReference<>() { });
    }

    /** Only independent, editable host triggers with the standard problem/recovery semantics. */
    public List<TriggerDefinition> thresholdTrigger(String triggerId) {
        return rpc.call("trigger.get", Map.of(
                "triggerids", List.of(triggerId), "editable", true, "monitored", true, "dependent", false,
                "filter", Map.of("templateid", "0", "flags", 0, "recovery_mode", 0, "type", 0),
                "output", List.of("triggerid", "description", "expression"),
                "selectFunctions", "extend",
                "selectItems", List.of("itemid", "hostid", "key_", "name", "value_type", "units"),
                "selectHosts", HOST_REF), new TypeReference<>() { });
    }

    /** Problem events of this exact trigger, including already recovered problems. */
    public List<Event> triggerProblemEvents(String triggerId, int limit) {
        return rpc.call("event.get", Map.of("source", 0, "object", 0, "objectids", List.of(triggerId),
                "value", 1, "output", List.of("eventid", "objectid", "clock", "ns"),
                "sortfield", List.of("clock", "eventid"), "sortorder", "DESC", "limit", limit),
                new TypeReference<>() { });
    }

    // ---------- данные ----------

    /** История за интервал, по возрастанию времени. В одном вызове — элементы одного типа значения. */
    public List<HistoryRecord> history(ValueType type, Collection<String> itemIds, Instant from, Instant till, int limit) {
        return history(type, itemIds, from, till, limit, "ASC");
    }

    /**
     * То же, но если записей больше {@code limit}, остаются самые свежие, а не самые старые; порядок — по возрастанию
     * времени. Для логов: у шумного сбоя строк десятки тысяч, и обрезка с начала окна выбросила бы сам сбой.
     */
    public List<HistoryRecord> latestHistory(ValueType type, Collection<String> itemIds, Instant from, Instant till,
                                             int limit) {
        List<HistoryRecord> newestFirst = history(type, itemIds, from, till, limit, "DESC");
        return newestFirst.reversed();
    }

    /** Читает всё окно одного элемента по порядку, не разрезая измерения внутри одной секунды. */
    public void scanHistory(ValueType type, String itemId, Instant from, Instant till, Consumer<HistoryRecord> visit) {
        var ids = List.of(itemId);
        final int pageSize = 4096;
        while (!from.isAfter(till)) {
            var page = history(type, ids, from, till, pageSize, "ASC");
            if (page.size() < pageSize) {
                page.forEach(visit);
                return;
            }
            long lastSecond = page.getLast().clock();
            page.stream().takeWhile(r -> r.clock() < lastSecond).forEach(visit);
            Instant boundary = Instant.ofEpochSecond(lastSecond);
            history(type, ids, boundary, boundary, null, "ASC").forEach(visit);
            from = boundary.plusSeconds(1);
        }
    }

    private List<HistoryRecord> history(ValueType type, Collection<String> itemIds, Instant from, Instant till,
                                        Integer limit, String order) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", "extend");
        p.put("history", type.code());
        p.put("itemids", itemIds);
        p.put("time_from", from.getEpochSecond());
        p.put("time_till", till.getEpochSecond());
        p.put("sortfield", List.of("clock", "ns"));
        p.put("sortorder", List.of(order, order));
        if (limit != null) {
            p.put("limit", limit);
        }
        return rpc.call("history.get", p, new TypeReference<>() { });
    }

    /** Часовые тренды: для длинной истории, где сырых значений уже нет. */
    public List<Trend> trends(Collection<String> itemIds, Instant from, Instant till) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", "extend");
        p.put("itemids", itemIds);
        p.put("time_from", from.getEpochSecond());
        p.put("time_till", till.getEpochSecond());
        return rpc.call("trend.get", p, new TypeReference<>() { });
    }

    /** Свои значения в элементы Zabbix (траппер или HTTP-агент с приёмом). */
    public PushResult push(List<PushValue> values) {
        return rpc.call("history.push", values, new TypeReference<>() { });
    }

    // ---------- проблемы и события ----------

    /** Открытые проблемы; {@code recent=true} — плюс недавно закрытые. */
    public List<Problem> problems(boolean recent) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", "extend");
        p.put("selectTags", "extend");
        p.put("recent", recent);
        p.put("sortfield", List.of("eventid"));
        p.put("sortorder", "DESC");
        return rpc.call("problem.get", p, new TypeReference<>() { });
    }

    /** Периоды проблем для сводки. Идентификаторы уже отобраны в сессии читателя модуля. */
    public List<ProblemPeriod> problemPeriods(List<Long> eventIds) {
        List<ProblemPeriod> result = new ArrayList<>();
        for (int start = 0; start < eventIds.size(); start += 500) {
            var batch = eventIds.subList(start, Math.min(start + 500, eventIds.size()));
            List<ProblemPeriod> recent = rpc.call("problem.get", Map.of(
                    "eventids", batch, "recent", true,
                    "output", List.of("eventid", "clock", "name", "severity", "r_clock")), new TypeReference<>() { });
            result.addAll(recent);
            var found = recent.stream().map(ProblemPeriod::eventid).collect(Collectors.toSet());
            var archived = batch.stream().filter(id -> !found.contains(id)).toList();
            if (!archived.isEmpty()) result.addAll(archivedProblems(archived));
        }
        return result;
    }

    private List<ProblemPeriod> archivedProblems(List<Long> ids) {
        List<Event> problems = eventFields(ids, List.of("eventid", "name", "clock", "severity", "r_eventid"));
        var recoveryIds = problems.stream().map(Event::recoveryEventId)
                .filter(id -> id != null && !id.equals("0")).distinct().toList();
        var recoveries = eventFields(recoveryIds, List.of("eventid", "clock")).stream()
                .collect(Collectors.toMap(Event::eventid, Function.identity()));
        if (problems.size() != ids.size() || recoveries.size() != recoveryIds.size()) {
            throw new ZabbixApiException("Не удалось прочитать историю всех событий смены", null, null);
        }
        return problems.stream().map(p -> {
            Event recovery = recoveries.get(p.recoveryEventId());
            return new ProblemPeriod(Long.parseLong(p.eventid()), p.clock(), p.name(), p.severity(),
                    recovery == null ? 0 : recovery.clock());
        }).toList();
    }

    private List<Event> eventFields(Collection<?> ids, List<String> fields) {
        if (ids.isEmpty()) return List.of();
        return rpc.call("event.get", Map.of("eventids", ids, "output", fields), new TypeReference<>() { });
    }

    /** События с хостами, тегами и историей действий. */
    public List<Event> events(Collection<String> eventIds) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", "extend");
        p.put("eventids", eventIds);
        p.put("selectHosts", HOST_REF);
        p.put("selectTags", "extend");
        p.put("select_acknowledges", "extend");
        return rpc.call("event.get", p, new TypeReference<>() { });
    }

    /** Комментарий к проблеме. Zabbix ограничивает длину сообщения, длинный текст обрезается. */
    public void comment(String eventId, String message) {
        acknowledge(eventId, ProblemUpdate.MESSAGE, truncate(message, COMMENT_LIMIT), null);
    }

    /** Пометить проблему симптомом другой (причина и симптомы, Zabbix 6.4+). */
    public void markSymptom(String eventId, String causeEventId) {
        acknowledge(eventId, ProblemUpdate.RANK_TO_SYMPTOM, null, causeEventId);
    }

    public void acknowledge(String eventId, int action, String message, String causeEventId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventids", List.of(eventId));
        p.put("action", action);
        if (message != null) {
            p.put("message", message);
        }
        if (causeEventId != null) {
            p.put("cause_eventid", causeEventId);
        }
        rpc.call("event.acknowledge", p, new TypeReference<Map<String, Object>>() { });
    }

    // ---------- изменение правил ----------

    /** Создать триггер. {@code expression} — в синтаксисе 7.0, например {@code avg(/host/key,5m)>0.1}. */
    public String createTrigger(String description, String expression, int priority, String comments) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("description", description);
        p.put("expression", expression);
        p.put("priority", priority);
        if (comments != null) {
            p.put("comments", comments);
        }
        Map<String, List<String>> result = rpc.call("trigger.create", p, new TypeReference<>() { });
        return result.get("triggerids").get(0);
    }

    /** Изменить поля триггера: {@code expression}, {@code priority}, {@code status} и т. д. */
    public void updateTrigger(String triggerId, Map<String, Object> fields) {
        Map<String, Object> p = new LinkedHashMap<>(fields);
        p.put("triggerid", triggerId);
        rpc.call("trigger.update", p, new TypeReference<Map<String, Object>>() { });
    }

    private static Map<String, Object> hostParams() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("output", HOST_REF);
        p.put("selectTags", "extend");
        p.put("selectHostGroups", List.of("groupid", "name"));
        p.put("monitored_hosts", true);
        return p;
    }

    /** Ограничение в единицах UTF-16 без разрыва суррогатной пары. */
    public static String truncate(String s, int max) {
        if (max <= 0) return "";
        if (s.length() <= max) return s;
        int end = max - 1;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end) + "…";
    }
}
