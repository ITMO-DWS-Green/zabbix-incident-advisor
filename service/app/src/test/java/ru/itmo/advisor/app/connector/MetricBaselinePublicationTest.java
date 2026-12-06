package ru.itmo.advisor.app.connector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.stream.MetricBaselineProcessor;
import ru.itmo.advisor.analysis.stream.MetricBaselineProcessor.Reading;
import ru.itmo.advisor.app.incident.ZabbixWriterImpl;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.PushResult;
import ru.itmo.advisor.zabbix.model.PushValue;
import ru.itmo.advisor.zabbix.model.Trend;
import ru.itmo.advisor.zabbix.model.ValueType;

class MetricBaselinePublicationTest {
    private static final Instant NOW = Instant.parse("2026-11-23T12:15:00Z");
    private static final Instant HOUR = NOW.truncatedTo(ChronoUnit.HOURS);
    private final ZabbixApi api = mock(ZabbixApi.class);
    private final List<Reading> published = new ArrayList<>();
    private final MetricBaselineProcessor processor = new MetricBaselineProcessor(published::addAll);
    private final MetricBaselineRefresh refresh = new MetricBaselineRefresh(api, processor, Clock.fixed(NOW, ZoneOffset.UTC));
    private final NdjsonParser parser = new NdjsonParser(new ObjectMapper());

    @Test
    void taggedCollectorUsesWeeklyThenDailyThenRecentMedianWithOriginalNanoseconds() {
        configure("41", "42", "43");
        List<Trend> trends = new ArrayList<>();
        for (int day = 1; day <= 21; day++) {
            double value = day % 7 == 0 ? 50 : 10;
            trends.add(trend("41", day, value));
            if (day <= 8) trends.add(trend("42", day, 20));
        }
        when(api.trends(any(), any(), any())).thenReturn(trends);
        when(api.latestHistory(eq(ValueType.UNSIGNED), eq(List.of("43")), any(), any(), anyInt()))
                .thenReturn(rows("43", 3, 5, 6, 8, 999));
        refresh.refresh();
        processor.onValues(parser.parse(String.join("\n",
                line("41", 0, "52", "advisor"), line("42", 0, "15", "advisor"),
                line("43", 3, "0", "advisor"), line("41", 2, "50", "advisor"),
                line("41", 0, "90", "unrelated"), line("141", 0, "11", "advisor"),
                line("41", 0, "NaN", "advisor"), line("42", 0, "oops", "advisor")), ItemValue.class));

        Instant t = NOW.plusNanos(123);
        assertThat(published).containsExactly(new Reading("141", t, 50), new Reading("241", t, 2),
                new Reading("142", t, 20), new Reading("242", t, -5),
                new Reading("143", t, 6), new Reading("243", t, -6));
        verify(api).trends(List.of("41", "42", "43"), HOUR.minus(Duration.ofDays(28)), HOUR.minusSeconds(1));
        verify(api).latestHistory(ValueType.UNSIGNED, List.of("43"), NOW.minusSeconds(3630), NOW.minusSeconds(31), 60);
    }

    @Test
    void refreshReplacesCatalogAndNeverFitsCurrentPointOrInventsMissingHistory() {
        configure("41");
        when(api.latestHistory(any(), any(), any(), any(), anyInt()))
                .thenReturn(rows("41", 1, 2, 3, 4));
        var input = parser.parse(line("41", 0, "7", "advisor"), ItemValue.class);
        refresh.refresh();
        processor.onValues(input);
        assertThat(published).isEmpty();

        when(api.latestHistory(any(), any(), any(), any(), anyInt()))
                .thenReturn(rows("41", 2, 3, 3, 5, 99));
        refresh.refresh();
        var delayed = line("41", 0, "7", "advisor")
                .replace(Long.toString(NOW.getEpochSecond()), Long.toString(NOW.minusSeconds(120).getEpochSecond()));
        processor.onValues(parser.parse(delayed, ItemValue.class));
        assertThat(published).isEmpty();
        processor.onValues(input);
        assertThat(published).extracting(Reading::value).containsExactly(3.0, 4.0);
        verify(api, times(1)).trends(any(), any(), any());

        when(api.taggedNumericItems("advisor")).thenReturn(List.of());
        refresh.refresh();
        published.clear();
        processor.onValues(input);
        assertThat(published).isEmpty();
    }

    @Test
    void retryAfterAPartialPushResendsOnlyMissingReadings() {
        var writer = new ZabbixWriterImpl(api);
        var stream = new MetricBaselineProcessor(writer::pushMetricReadings);
        stream.replaceModels(NOW, Map.of("41", new MetricBaselineProcessor.Model("141", "241", t -> OptionalDouble.of(20))));
        var line = line("41", 0, "18", "advisor");
        var readings = parser.parse(line + "\n" + line, ItemValue.class);
        var norm = new PushValue("141", null, null, "20.0", NOW.getEpochSecond(), 123);
        var deviation = new PushValue("241", null, null, "-2.0", NOW.getEpochSecond(), 123);
        var ok = new PushResult.Entry("141", null);
        when(api.push(List.of(norm, deviation))).thenReturn(new PushResult("success",
                List.of(ok, new PushResult.Entry("241", "Item is disabled."))));
        when(api.push(List.of(deviation))).thenReturn(new PushResult("success", List.of(new PushResult.Entry("241", null))));

        assertThatThrownBy(() -> stream.onValues(readings)).isInstanceOf(ZabbixApiException.class)
                .hasMessageContaining("241");
        stream.replaceModels(NOW.plusSeconds(5), Map.of("41",
                new MetricBaselineProcessor.Model("141", "241", t -> OptionalDouble.of(25))));
        stream.onValues(readings);
        stream.onValues(readings);
        verify(api).push(List.of(norm, deviation));
        verify(api).push(List.of(deviation));
        verify(api, times(2)).push(any());
    }

    private void configure(String... ids) {
        List<Item> sources = new ArrayList<>(), outputs = new ArrayList<>();
        for (String id : ids) {
            sources.add(item(id, "latency", id.equals("43") ? 3 : 0));
            outputs.add(item("1" + id, "advisor.norm[" + id + "]", 0));
            outputs.add(item("2" + id, "advisor.deviation[" + id + "]", 0));
        }
        when(api.taggedNumericItems("advisor")).thenReturn(sources);
        when(api.taggedNumericItems(Item.BASELINE_TAG)).thenReturn(outputs);
    }

    private static Item item(String id, String key, int type) {
        return new Item(id, "10", key, key, type, "ms", List.of(), List.of(), null, null, 0, 0);
    }

    private static List<HistoryRecord> rows(String id, int... values) {
        return IntStream.range(0, values.length).mapToObj(i -> new HistoryRecord(id,
                NOW.minusSeconds(90 - i).getEpochSecond(), 0, String.valueOf(values[i]), null, null, null, null)).toList();
    }

    private static Trend trend(String id, int daysAgo, double avg) {
        return new Trend(id, HOUR.minus(Duration.ofDays(daysAgo)).getEpochSecond(), 60, avg, avg, avg);
    }

    private static String line(String id, int type, String value, String tag) {
        return """
                {"itemid":%s,"type":%d,"clock":%d,"ns":123,"value":"%s","item_tags":[{"tag":"%s","value":""}]}
                """.formatted(id, type, NOW.getEpochSecond(), value, tag).strip();
    }
}
