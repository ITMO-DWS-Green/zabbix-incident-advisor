package ru.itmo.advisor.app.tuning;

import java.util.Optional;
import java.util.regex.Pattern;
import ru.itmo.advisor.zabbix.model.TriggerDefinition;
import ru.itmo.advisor.zabbix.model.ValueType;

/** Accept one history function compared to one literal. Never inline a macro or rewrite a compound rule. */
record ThresholdRule(String triggerId, String name, String itemId, String host, String metric, String units,
                     ValueType type, String left, String operator, String literal, long windowSeconds) {
    private static final Pattern COMPARISON = Pattern.compile(
            "\\s*\\{(\\d+)}\\s*([<>]=?)\\s*(-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?)\\s*");
    private static final Pattern PERIOD = Pattern.compile("\\$,([1-9]\\d{0,5})([smh]?)");

    static Optional<ThresholdRule> from(TriggerDefinition t) {
        var match = COMPARISON.matcher(t.expression());
        if (!match.matches() || t.functions().size() != 1 || t.items().size() != 1 || t.hosts().size() != 1) {
            return Optional.empty();
        }
        var function = t.functions().getFirst();
        var item = t.items().getFirst();
        var host = t.hosts().getFirst();
        if (!match.group(1).equals(function.functionid()) || !function.itemid().equals(item.itemid())
                || !item.hostid().equals(host.hostid()) || (item.valueType() != 0 && item.valueType() != 3)
                || !Double.isFinite(Double.parseDouble(match.group(3)))) return Optional.empty();

        String query = "/" + host.host() + "/" + item.key();
        long seconds = 0;
        String left;
        if ("last".equals(function.function()) && "$".equals(function.parameter())) {
            left = "last(" + query + ")";
        } else {
            var period = PERIOD.matcher(function.parameter());
            if (!"avg".equals(function.function()) || !period.matches()) return Optional.empty();
            seconds = Long.parseLong(period.group(1)) * switch (period.group(2)) {
                case "h" -> 3600;
                case "m" -> 60;
                default -> 1;
            };
            if (seconds > 3600) return Optional.empty();
            left = "avg(" + query + "," + function.parameter().substring(2) + ")";
        }
        return Optional.of(new ThresholdRule(t.triggerid(), t.description(), item.itemid(), host.host(), item.name(),
                item.units(), item.type(), left, match.group(2), match.group(3), seconds));
    }

    String expression(String threshold) {
        return left + operator + threshold;
    }
}
