package ru.itmo.advisor.app.noise;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import ru.itmo.advisor.zabbix.model.TriggerRule;
import ru.itmo.advisor.zabbix.model.ValueType;

/** До и после в синтаксисе Zabbix. Для RECOVERY поле after задаёт отдельное условие OK. */
public record TriggerSuggestion(Kind kind, String before, String after) {
    public enum Kind { WINDOW, RECOVERY, THRESHOLD }

    private static final Pattern COMPARISON = Pattern.compile("\\{(\\d+)\\}\\s*(>=|<=|>|<)\\s*(-?\\d+(?:\\.\\d+)?)");
    private static final Pattern WINDOW = Pattern.compile("\\$,([1-9]\\d{0,5})([smhd]?)");

    static List<TriggerSuggestion> forRule(TriggerRule rule, int shortMinutes) {
        if (rule.status() != 0 || rule.flags() != 0 || (rule.templateid() != null && !"0".equals(rule.templateid()))
                || rule.recoveryMode() != 0
                || rule.functions().size() != 1 || rule.items().size() != 1 || rule.hosts().size() != 1) {
            return List.of();
        }
        var comparison = COMPARISON.matcher(rule.expression().strip());
        var fn = rule.functions().getFirst();
        var item = rule.items().getFirst();
        if (!comparison.matches() || !fn.functionid().equals(comparison.group(1))
                || !fn.itemid().equals(item.itemid()) || !item.hostid().equals(rule.hosts().getFirst().hostid())
                || (item.valueType() != ValueType.FLOAT.code() && item.valueType() != ValueType.UNSIGNED.code())
                || !item.key().matches("[A-Za-z0-9._-]+")) {
            return List.of();
        }

        String path = "/" + rule.hosts().getFirst().host() + "/" + item.key();
        String operator = comparison.group(2);
        boolean high = operator.startsWith(">");
        String call;
        String windowCall = null;
        if ("last".equals(fn.function()) && "$".equals(fn.parameter())) {
            call = "last(" + path + ")";
            windowCall = (high ? "min(" : "max(") + path + "," + shortMinutes + "m)";
        } else {
            var window = WINDOW.matcher(fn.parameter());
            if (!List.of("avg", "min", "max").contains(fn.function()) || !window.matches()) {
                return List.of();
            }
            String prefix = fn.function() + "(" + path + ",";
            call = prefix + window.group(1) + window.group(2) + ")";
            long seconds = Long.parseLong(window.group(1)) * switch (window.group(2)) {
                case "m" -> 60;
                case "h" -> 3600;
                case "d" -> 86400;
                default -> 1;
            };
            // У длинного max для верхнего порога (min для нижнего) даже одиночный пик живёт дольше.
            if (seconds < 86400 && !fn.function().equals(high ? "max" : "min")) {
                long longer = Math.min(86400, Math.max(2 * seconds, shortMinutes * 60L));
                windowCall = prefix + (longer % 60 == 0 ? longer / 60 + "m" : longer + "s") + ")";
            }
        }
        String literal = comparison.group(3);
        String before = call + operator + literal;
        List<TriggerSuggestion> suggestions = new ArrayList<>();
        if (windowCall != null) {
            suggestions.add(new TriggerSuggestion(Kind.WINDOW, before, windowCall + operator + literal));
        }
        BigDecimal threshold = new BigDecimal(literal);
        BigDecimal step = threshold.abs().movePointLeft(1);
        if (step.signum() != 0) {
            if (!high) {
                step = step.negate();
            }
            String recovery = threshold.subtract(step).stripTrailingZeros().toPlainString();
            String raised = threshold.add(step).stripTrailingZeros().toPlainString();
            suggestions.add(new TriggerSuggestion(Kind.RECOVERY, before, call + (high ? "<=" : ">=") + recovery));
            suggestions.add(new TriggerSuggestion(Kind.THRESHOLD, before, call + operator + raised));
        }
        return suggestions;
    }

    Map<String, Object> fields() {
        return kind == Kind.RECOVERY ? Map.of("recovery_mode", 1, "recovery_expression", after)
                : Map.of("expression", after);
    }
}
