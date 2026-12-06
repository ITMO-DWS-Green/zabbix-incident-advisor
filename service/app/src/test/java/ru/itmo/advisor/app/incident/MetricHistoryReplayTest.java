package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.START;
import static ru.itmo.advisor.domain.fixtures.IncidentFixtures.incident;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.Test;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.domain.model.MetricAssessment;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.HistoryRecord;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Trend;
import ru.itmo.advisor.zabbix.model.ValueType;

/** Replay the inclusive, second-resolution time filter and shared limit of history.get. */
class MetricHistoryReplayTest {
    private static final Instant END = START.plus(Duration.ofHours(48));

    @Test
    void bothItemsKeepReferenceOnsetAndTailUnderSharedLimitWithTrendsDisabled() {
        var api = new LimitedApi();
        Instant begin = MetricSeries.referenceBefore(START).from();
        for (Instant at = begin; at.isBefore(END); at = at.plusSeconds(60)) {
            api.rows.add(row("1", at, at.isBefore(START) ? 100 : 400));
            if (at.getEpochSecond() % 120 == 0) api.rows.add(row("2", at, at.isBefore(START) ? 20 : 80));
        }
        var context = new ZabbixContextSource(api, properties(), mock(ZabbixGraphDiscovery.class))
                .load(incident(109, "db", "latency high", START), ServiceGraph.empty(), END);
        assertThat(context.metrics()).hasSize(2).allSatisfy(s -> {
            int step = s.item().itemId().equals("1") ? 60 : 120;
            assertThat(s.earlier().getFirst().time()).isEqualTo(begin);
            assertThat(s.points()).extracting(MetricSeries.Point::time)
                    .isSorted().doesNotHaveDuplicates().contains(START, END.minusSeconds(step));
            assertThat(s.missingHistory()).isNotEmpty();
            assertThat(s.trendsUnavailable()).isTrue();
        });
        var result = new RobustDeviationDetector().assess(context);
        assertThat(result.deviations()).hasSize(2).allSatisfy(d -> assertThat(d.startedAt()).isEqualTo(START));
        assertThat(result.assessments()).allSatisfy(a -> {
            assertThat(a.trendHours()).isZero();
            assertThat(a.currentState()).isEqualTo(MetricAssessment.Phase.DEVIATING);
            assertThat(a.current().last()).isAfter(END.minusSeconds(180));
        });
        assertThat(api.requests).isLessThan(80);
        assertThat(api.read).isLessThan(api.rows.size() / 8);
        System.out.printf("48h replay: history.get=%d, returned=%d, unique retained=%d, source=%d, trend.get=%d%n",
                api.requests, api.read, context.metrics().stream().mapToInt(s -> s.points().size() + s.earlier().size()).sum(),
                api.rows.size(), api.trendRequests);
    }

    @Test
    void cappedSecondIsMarkedAndDuplicatesDoNotDependOnServerTieOrder() {
        var api = new LimitedApi();
        for (int ns = 0; ns < 35; ns++) api.rows.add(row("1", START.plusNanos(ns), 400));
        api.rows.add(row("1", START.plusSeconds(1), 100));
        api.rows.add(row("1", START.plusSeconds(1), 100));
        api.rows.add(row("1", START.plusSeconds(2), 100));
        api.rows.add(row("1", START.plusSeconds(2), 400));
        var window = new ru.itmo.advisor.domain.model.TimeWindow(START.minusSeconds(900), START.plusSeconds(3));
        var single = new MetricHistoryReader(api, ValueType.FLOAT, 8)
                .read(List.of("1"), window, START, START.minusSeconds(300), List.of()).get("1");
        assertThat(single.missing).anyMatch(gap -> gap.contains(START) && !gap.contains(START.plusSeconds(1)));
        assertThat(single.points(window)).containsExactly(new MetricSeries.Point(START.plusSeconds(1), 100),
                new MetricSeries.Point(START.plusSeconds(2), Double.NaN));
    }

    private static AdvisorProperties properties() {
        return new AdvisorProperties(null, null, new AdvisorProperties.Analysis(null, null, null, null, 8, null),
                null, null, null);
    }

    private static HistoryRecord row(String id, Instant at, double value) {
        return new HistoryRecord(id, at.getEpochSecond(), at.getNano(), Double.toString(value), null, null, null, null);
    }

    static final class LimitedApi extends ZabbixApi {
        final List<HistoryRecord> rows = new ArrayList<>();
        int requests, read, trendRequests;

        LimitedApi() { super(null); }

        @Override public List<Host> hostsByName(Collection<String> names) {
            return List.of(new Host("10", "db", "db", List.of(), List.of()));
        }

        @Override public List<Item> items(Collection<String> hosts) {
            return List.of("1", "2").stream().map(id -> new Item(id, "10", "latency", "latency." + id, 0, "ms",
                    List.of(), List.of(new ru.itmo.advisor.zabbix.model.HostRef("10", "db", "db")), null, null, 0, 0)).toList();
        }

        @Override public List<Trend> trends(Collection<String> ids, Instant from, Instant to) {
            trendRequests++;
            throw new ZabbixApiException("disabled", -32602, null);
        }

        @Override public List<HistoryRecord> history(ValueType type, Collection<String> ids, Instant from, Instant to, int limit) {
            return page(ids, from, to, limit, false);
        }

        @Override public List<HistoryRecord> latestHistory(ValueType type, Collection<String> ids, Instant from, Instant to, int limit) {
            return page(ids, from, to, limit, true);
        }

        private List<HistoryRecord> page(Collection<String> ids, Instant from, Instant to, int limit, boolean latest) {
            assertThat(limit).isLessThanOrEqualTo(8);
            Comparator<HistoryRecord> order = Comparator.comparingLong(HistoryRecord::clock);
            var result = rows.stream().filter(r -> ids.contains(r.itemid()) && r.clock() >= from.getEpochSecond()
                            && r.clock() <= to.getEpochSecond()).sorted(latest ? order.reversed() : order)
                    .limit(limit).toList().reversed();
            requests++;
            read += result.size();
            return result;
        }
    }
}
