package ru.itmo.advisor.app.noise;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.only;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.TriggerEvent;
import ru.itmo.advisor.zabbix.model.TriggerRule;

class NoisyTriggerServiceTest {
    private final Instant to = Instant.parse("2026-12-01T00:00:00Z");
    private final Instant from = to.minus(Duration.ofDays(7));
    private final ZabbixApi api = mock(ZabbixApi.class);
    private final ZabbixWriter writer = mock(ZabbixWriter.class);
    private final NoisyTriggerService service = new NoisyTriggerService(api, writer, Clock.fixed(to, ZoneOffset.UTC));

    @Test
    void ranksLinkedRecoveriesAcrossPagesAndCountsOnlyNaturalShortClosures() {
        List<TriggerEvent> first = new ArrayList<>();
        for (int id = 1; id <= 500; id++) {
            // Первые 493 события — незакрытые проблемы другого триггера в ту же секунду.
            first.add(problem(id, id <= 493 ? "quiet" : "42", id <= 493 ? "0" : "" + (id + 1000)));
        }
        when(api.triggerProblems(from, to, "1", 500, null)).thenReturn(first);
        when(api.triggerProblems(from, to, "501", 500, null)).thenReturn(List.of(
                problem(501, "42", "0"), problem(502, "42", "9999"),
                problem(503, "43", "1503"), problem(504, "43", "1504"), problem(505, "43", "1505")));
        when(api.triggerRecoveries(LongStream.rangeClosed(1494, 1500).mapToObj(Long::toString).toList()))
                .thenReturn(List.of(ok(1494, "42", 1, null, null), ok(1495, "42", 1, "0", "0"),
                        ok(1496, "42", 299, "0", "0"), ok(1497, "42", 300, null, null),
                        ok(1498, "42", 2, "17", null), ok(1499, "42", 2, null, "9"),
                        ok(1500, "42", 2, null, null)));
        when(api.triggerRecoveries(List.of("9999", "1503", "1504", "1505"))).thenReturn(List.of(
                ok(1503, "43", 3, null, null), ok(1504, "43", 3, null, null), ok(1505, "43", 3, null, null)));
        when(api.triggerRules(anyCollection())).thenReturn(List.of(rule("43", "{8}>100"), rule("42", "{8}>100")));

        var report = service.report(5);
        assertThat(report.rows()).extracting(NoisyTriggerService.Row::triggerId).containsExactly("42", "43");
        var row = report.rows().getFirst();
        assertThat(row.firings()).isEqualTo(9);
        assertThat(row.closed()).isEqualTo(7);
        assertThat(row.meanSeconds()).isEqualTo(607.0 / 7);
        assertThat(row.shortRecoveries()).isEqualTo(4);
        assertThat(row.shortShare()).isEqualTo(4.0 / 9);
        assertThat(row.suggestions()).extracting(TriggerSuggestion::after).containsExactly(
                "avg(/host/key,5m)>100", "avg(/host/key,1m)<=90", "avg(/host/key,1m)>110");
        verifyNoInteractions(writer);
    }

    @Test
    void confirmedPreviewIsRecomputedForOnlyItsTriggerAndCannotBeReplayedOrEdited() {
        when(api.triggerProblems(from, to, "1", 500, "42")).thenReturn(List.of(
                problem(1, "42", "5"), problem(2, "42", "6"), problem(3, "42", "7")));
        when(api.triggerRecoveries(List.of("5", "6", "7"))).thenReturn(List.of(
                ok(5, "42", 1, null, null), ok(6, "42", 1, null, null), ok(7, "42", 1, null, null)));
        var rule = rule("42", "{8}>100");
        when(api.triggerRules(List.of("42"))).thenReturn(List.of(rule));
        var approved = TriggerSuggestion.forRule(rule, 5).getLast();
        assertThat(service.apply("42", 5, new TriggerSuggestion(approved.kind(), approved.before(), "0=0"))).isFalse();
        verifyNoInteractions(writer);
        assertThat(service.apply("42", 5, approved)).isTrue();
        when(api.triggerRules(List.of("42"))).thenReturn(List.of(rule("42", "{8}>110")));
        assertThat(service.apply("42", 5, approved)).isFalse();
        verify(writer, only()).updateTrigger("42", Map.of("expression", "avg(/host/key,1m)>110"));
    }

    @Test
    void respectsExistingRulesAndTheDirectionOfTheThreshold() {
        var base = rule("42", "{8}<20");
        var proposals = TriggerSuggestion.forRule(base, 5);
        assertThat(proposals.get(1).fields()).isEqualTo(Map.of(
                "recovery_mode", 1, "recovery_expression", "avg(/host/key,1m)>=22"));
        assertThat(proposals.getLast().after()).isEqualTo("avg(/host/key,1m)<18");
        for (String expression : List.of("{8}>{$LIMIT}", "{8}>10 or {8}<1", "{999}>20")) {
            assertThat(TriggerSuggestion.forRule(rule("42", expression), 5)).isEmpty();
        }
        for (var custom : List.of(
                new TriggerRule("42", "", "{8}<20", "9", 0, 0, 0, base.functions(), base.items(), base.hosts()),
                new TriggerRule("42", "", "{8}<20", "0", 0, 0, 1, base.functions(), base.items(), base.hosts()),
                new TriggerRule("42", "", "{8}<20", "0", 4, 0, 0, base.functions(), base.items(), base.hosts()))) {
            assertThat(TriggerSuggestion.forRule(custom, 5)).isEmpty();
        }
    }

    private TriggerEvent problem(int id, String trigger, String recovery) {
        return new TriggerEvent("" + id, trigger, from.getEpochSecond(), 0, recovery, null, null, null);
    }

    private TriggerEvent ok(int id, String trigger, int seconds, String user, String correlation) {
        return new TriggerEvent("" + id, trigger, from.getEpochSecond() + seconds, 0, null, user, correlation, null);
    }

    private static TriggerRule rule(String id, String expression) {
        var item = new Item("7", "1", "", "key", 0, "", null, null, null, null, 0, 0);
        return new TriggerRule(id, "Триггер " + id, expression, "0", 0, 0, 0,
                List.of(new TriggerRule.Function("8", "7", "avg", "$,1m")),
                List.of(item), List.of(new HostRef("1", "host", "Host")));
    }
}
