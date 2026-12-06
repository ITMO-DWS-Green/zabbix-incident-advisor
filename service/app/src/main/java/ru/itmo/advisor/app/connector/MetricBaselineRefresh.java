package ru.itmo.advisor.app.connector;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.analysis.metrics.SeasonalBaseline;
import ru.itmo.advisor.analysis.stream.MetricBaselineProcessor;
import ru.itmo.advisor.domain.model.MetricSeries;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.ZabbixApiException;
import ru.itmo.advisor.zabbix.model.Item;

@Component
public class MetricBaselineRefresh {
    private static final Logger LOG = LoggerFactory.getLogger(MetricBaselineRefresh.class);
    private static final Duration RECENT = Duration.ofHours(1);
    private static final int TREND_BATCH = 20;
    private final ZabbixApi api;
    private final MetricBaselineProcessor processor;
    private final Clock clock;
    private Map<String, Fit> fits = Map.of();

    private record Fit(Instant hour, SeasonalBaseline seasonal) { }
    private record Source(Item item, String normId, String deviationId) { }

    public MetricBaselineRefresh(ZabbixApi api, MetricBaselineProcessor processor, Clock clock) {
        this.api = api;
        this.processor = processor;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${advisor.baseline.refresh-interval:PT5M}")
    public void refresh() {
        // Leave time for the connector to deliver values collected during the refresh.
        Instant cutoff = clock.instant().minusSeconds(30).truncatedTo(ChronoUnit.SECONDS);
        var sources = configuredSources();
        var updated = seasonalFits(sources, cutoff.truncatedTo(ChronoUnit.HOURS));
        var models = new HashMap<String, MetricBaselineProcessor.Model>();
        for (var source : sources) {
            Item item = source.item();
            Fit fit = updated.get(item.itemid());
            var recent = fit != null && fit.seasonal().coversEveryHour()
                    ? OptionalDouble.empty() : recentMedian(item, cutoff);
            models.put(item.itemid(), new MetricBaselineProcessor.Model(source.normId(), source.deviationId(), time -> {
                var seasonal = fit == null ? OptionalDouble.empty() : fit.seasonal().forecast(time);
                if (seasonal.isPresent()) return seasonal;
                return !time.isBefore(cutoff) && time.isBefore(cutoff.plus(RECENT)) ? recent : OptionalDouble.empty();
            }));
        }
        // Replace the entire catalog only after all required reads succeed.
        processor.replaceModels(clock.instant(), models);
        fits = updated;
    }

    private List<Source> configuredSources() {
        var byHost = new HashMap<String, Map<String, String>>();
        for (Item output : api.taggedNumericItems(Item.BASELINE_TAG)) {
            byHost.computeIfAbsent(output.hostid(), k -> new HashMap<>()).put(output.key(), output.itemid());
        }
        var result = new ArrayList<Source>();
        for (Item item : api.taggedNumericItems("advisor")) {
            var outputs = byHost.getOrDefault(item.hostid(), Map.of());
            String norm = outputs.get("advisor.norm[" + item.itemid() + "]");
            String deviation = outputs.get("advisor.deviation[" + item.itemid() + "]");
            if (norm != null && deviation != null && !item.baselineOutput()) {
                result.add(new Source(item, norm, deviation));
            }
        }
        return result;
    }

    private Map<String, Fit> seasonalFits(List<Source> sources, Instant hour) {
        var updated = new HashMap<String, Fit>();
        var missing = new ArrayList<String>();
        for (var source : sources) {
            String id = source.item().itemid();
            Fit previous = fits.get(id);
            if (previous != null) updated.put(id, previous);
            if (previous == null || !hour.equals(previous.hour())) missing.add(id);
        }
        for (int i = 0; i < missing.size(); i += TREND_BATCH) {
            var batch = missing.subList(i, Math.min(i + TREND_BATCH, missing.size()));
            var trends = new HashMap<String, List<MetricSeries.HourlyTrend>>();
            try {
                for (var row : api.trends(batch, hour.minus(SeasonalBaseline.LOOKBACK), hour.minusSeconds(1))) {
                    trends.computeIfAbsent(row.itemid(), k -> new ArrayList<>()).add(new MetricSeries.HourlyTrend(
                            Instant.ofEpochSecond(row.clock()), row.num(), row.min(), row.avg(), row.max()));
                }
                for (String id : batch) {
                    updated.put(id, new Fit(hour, new SeasonalBaseline(trends.getOrDefault(id, List.of()), hour)));
                }
            } catch (ZabbixApiException ex) {
                LOG.warn("Тренды для {} элементов недоступны, повтор при обновлении нормы: {}", batch.size(), ex.getMessage());
            }
        }
        return updated;
    }

    private OptionalDouble recentMedian(Item item, Instant cutoff) {
        var points = api.latestHistory(item.type(), List.of(item.itemid()), cutoff.minus(RECENT), cutoff.minusSeconds(1), 60)
                .stream().map(row -> new MetricSeries.Point(Instant.ofEpochSecond(row.clock(), row.ns()), row.asDouble()))
                .toList();
        return SeasonalBaseline.recentMedian(points);
    }
}
