package ru.itmo.advisor.app.coverage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.app.coverage.TriggerEvidenceRepository.Evidence;
import ru.itmo.advisor.app.coverage.TriggerRecommendationService.Rule;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.ValueType;

class TriggerRecommendationTest {
    private static final Instant NOW = Instant.parse("2026-10-10T12:00:00Z");
    private static final Instant WEEK = NOW.minus(Duration.ofDays(7));
    private final ZabbixApi zabbix = mock(ZabbixApi.class);
    private final ZabbixWriter writer = mock(ZabbixWriter.class);
    private final TriggerEvidenceRepository repository = mock(TriggerEvidenceRepository.class);
    private final TriggerRecommendationService service = new TriggerRecommendationService(zabbix, writer, repository,
            Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void previewsDistinctTransitionsAndDoesNotCountAnAlreadyOpenProblemAtTheBoundary() {
        arrange("10", "20", "60", "80");
        when(zabbix.latestHistory(ValueType.FLOAT, List.of("17"), Instant.EPOCH, WEEK.minusSeconds(1), 3))
                .thenReturn(List.of(row(-3, "66"), row(-2, "65"), row(-1, "64")));
        history("70", "71", "12", "80", "10", "41", "42", "43", "44", "12", "43", "43", "43");
        var result = service.preview("17");
        assertThat(result.rule().expression()).isEqualTo("count(/db/metric[a],#3,\"gt\",\"40\")=3");
        assertThat(result.week().firings()).isEqualTo(2);
        assertThat(result.week().samples()).isEqualTo(13);
        assertThat(result.week().firstSample()).isEqualTo(WEEK);
        assertThat(result.week().lastSample()).isEqualTo(WEEK.plusSeconds(12));
        verifyNoInteractions(writer);
    }

    @Test
    void refusesContradictoryEvidenceMissingHistoryOrMissingAnalysis() {
        arrange("10", "30", "20", "70");
        assertThat(service.preview("17").rule()).isNull();
        arrange("10", "20", "30", "40");
        history("9", "8");
        assertThat(service.preview("17").rule()).isNull();
        when(repository.forItem(any(), any(), any(), any())).thenReturn(new Evidence(0, null, null, null, null));
        assertThat(service.preview("17").reason()).contains("нет завершённых разборов");
        verifyNoInteractions(writer);
    }

    @Test
    void createsOnlyTheReviewedRuleAndCannotCreateItAgainAfterCoverageChanges() {
        arrange("80", "90", "10", "20");
        history("85", "80", "85", "20", "15", "10", "80");
        var preview = service.preview("17");
        assertThat(preview.week().firings()).isEqualTo(1);
        var rule = preview.rule();
        assertThat(rule.expression()).isEqualTo("count(/db/metric[a],#3,\"lt\",\"50\")=3");
        assertThat(service.create("17", new Rule(rule.description(), rule.expression(), 5))).isEmpty();
        verifyNoInteractions(writer);
        when(writer.createTrigger(eq(rule.description()), eq(rule.expression()), eq(2), any())).thenReturn("123");
        assertThat(service.create("17", rule)).contains("123");
        when(zabbix.hasMonitoredTrigger("17")).thenReturn(true);
        assertThat(service.create("17", rule)).isEmpty();
        verify(writer, times(1)).createTrigger(any(), any(), eq(2), any());
    }

    @Test
    void preservesUnsignedPrecisionAndCanSeparateAdjacentIntegerStatesInEitherDirection() {
        var down = TriggerThreshold.fit(evidence("1", "1", "0", "0"), ValueType.UNSIGNED).orElseThrow();
        assertThat(down.value()).isEqualByComparingTo("1");
        assertThat(down.matches(BigDecimal.ZERO)).isTrue();
        assertThat(down.matches(BigDecimal.ONE)).isFalse();
        var up = TriggerThreshold.fit(evidence("9007199254740992", "9007199254740992",
                "9007199254740993", "9007199254740993"), ValueType.UNSIGNED).orElseThrow();
        assertThat(up.matches(new BigDecimal("9007199254740993"))).isTrue();
        assertThat(up.matches(new BigDecimal("9007199254740992"))).isFalse();
    }

    private void arrange(String lo, String hi, String faultLo, String faultHi) {
        var item = new Item("17", "1", "Неизвестная метрика", "metric[a]", 0, "", List.of(),
                List.of(new HostRef("1", "db", "База")), null, null, 0, 0);
        when(zabbix.monitoredItem("17")).thenReturn(Optional.of(item));
        when(repository.forItem("db", "17", NOW.minus(Duration.ofDays(30)), NOW))
                .thenReturn(evidence(lo, hi, faultLo, faultHi));
    }

    private static Evidence evidence(String lo, String hi, String faultLo, String faultHi) {
        return new Evidence(2, new BigDecimal(lo), new BigDecimal(hi), new BigDecimal(faultLo), new BigDecimal(faultHi));
    }

    private void history(String... values) {
        doAnswer(call -> {
            Consumer<HistoryRecord> visitor = call.getArgument(4);
            for (int i = 0; i < values.length; i++) visitor.accept(row(i, values[i]));
            return null;
        }).when(zabbix).scanHistory(eq(ValueType.FLOAT), eq("17"), eq(WEEK), eq(NOW.minusSeconds(1)), any());
    }

    private static HistoryRecord row(int offset, String value) {
        return new HistoryRecord("17", WEEK.getEpochSecond() + offset, 0, value, null, null, null, null);
    }
}
