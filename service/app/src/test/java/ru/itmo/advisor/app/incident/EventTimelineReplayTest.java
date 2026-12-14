package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import ru.itmo.advisor.analysis.explain.TemplateExplanationWriter;
import ru.itmo.advisor.analysis.graph.LogServiceGraphProvider;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.analysis.ranking.GraphWindowMergePolicy;
import ru.itmo.advisor.analysis.ranking.NoCauseSymptomPolicy;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.ExpectedEventRepository;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.model.Suspect;
import ru.itmo.advisor.domain.model.ZabbixEvent;
import ru.itmo.advisor.domain.port.LlmClient;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Trend;

/** Both revisions run the entire project event stream, without historical incident assignments or fault labels. */
class EventTimelineReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    record Window(String id, Instant from, Instant to, List<Long> events) { }
    record Capture(String name, boolean omitHeapTrigger, List<Host> hosts, List<Item> items, List<Trend> trends,
                   List<ZabbixEvent> events, List<Window> cases) { }
    record Answer(Instant published, String top, List<String> top3, String diagnosis, List<String> reasons) { }
    record Episode(long eventId, Instant start, List<Long> events, Answer first, String error) { }
    record Result(String id, List<Episode> episodes) { }

    @Test
    @EnabledIfEnvironmentVariable(named = "ADVISOR_EVENT_REPLAY_DIR", matches = ".+")
    void replayCapturedEventsAndHistory() throws Exception {
        Path dir = Path.of(System.getenv("ADVISOR_EVENT_REPLAY_DIR"));
        Path report = Path.of(System.getenv("ADVISOR_EVENT_REPLAY_REPORT"));
        Files.createDirectories(report);
        try (var files = Files.list(dir)) {
            var manifests = files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
            assertThat(manifests).as("captured project manifests").isNotEmpty();
            for (var file : manifests) {
                var capture = JSON.readValue(file.toFile(), Capture.class);
                var result = replay(capture, dir.resolve(capture.name() + ".jsonl.gz"));
                assertThat(result).hasSize(capture.cases().size());
                JSON.writeValue(report.resolve(capture.name() + ".json").toFile(), result);
            }
        }
    }

    private static List<Result> replay(Capture capture, Path history) throws Exception {
        var clock = new ReplayClock();
        var api = new RecordedZabbixApi(capture.hosts(), capture.items(), capture.trends(), history);
        var properties = new AdvisorProperties(null, null, null, null, null, null);
        var catalog = mock(GraphCatalogRepository.class);
        when(catalog.record(any(), any())).thenAnswer(c -> new Catalog(c.getArgument(0), c.getArgument(1)));
        var source = new ZabbixContextSource(api, properties, new ZabbixGraphDiscovery(api, catalog, JSON));
        var hostInfo = source.catalog(Instant.EPOCH, false).hosts();
        when(catalog.at(any())).thenAnswer(c -> Optional.of(new Catalog(c.getArgument(0), hostInfo)));
        var provider = new LogServiceGraphProvider(new TagServiceGraphProvider());
        // Refresh synchronously on the first read in each minute. A background thread would race virtual time.
        var cache = mock(ServiceGraphCache.class);
        Map<Long, ServiceGraph> graphs = new HashMap<>();
        when(cache.get()).thenAnswer(c -> graphs.computeIfAbsent(clock.instant().getEpochSecond() / 60,
                minute -> provider.build(source.discover(source.catalog(clock.instant(), false), clock.instant(), List.of()))));
        var repository = new InMemoryIncidentRepository();
        var scheduler = mock(AnalysisScheduler.class);
        Map<UUID, Instant> due = new LinkedHashMap<>();
        doAnswer(call -> {
            due.putIfAbsent(call.getArgument(0), clock.instant().plus(properties.analysis().delay()));
            return null;
        }).when(scheduler).scheduleDefault(any());
        var ingest = new IncidentService(repository, scheduler, new GraphWindowMergePolicy(properties.incident().mergeWindow()),
                cache, properties, mock(ExpectedEventRepository.class));
        var analysis = new AnalysisService(repository, source, provider, new RobustDeviationDetector(),
                new PatternLogEvidenceExtractor(), new GraphEvidenceRanker(),
                new TemplateExplanationWriter(mock(LlmClient.class)), new NoCauseSymptomPolicy(),
                mock(ZabbixWriter.class), properties, clock, mock(AnalysisCommentDelivery.class), mock(AdvisorMetrics.class));
        var events = new TreeMap<Instant, List<ZabbixEvent>>();
        capture.events().forEach(e -> events.computeIfAbsent(e.time(), t -> new ArrayList<>()).add(e));
        var first = new HashMap<UUID, Answer>();
        var results = new ArrayList<Result>();
        for (Window w : capture.cases().stream().sorted(Comparator.comparing(Window::to)).toList()) {
            while (true) {
                var next = due.entrySet().stream().min(Map.Entry.<UUID, Instant>comparingByValue()
                        .thenComparingLong(e -> repository.find(e.getKey()).orElseThrow().problemEventId()));
                var tick = events.isEmpty() ? null : events.firstKey();
                if (tick != null && !tick.isAfter(w.to()) && (next.isEmpty() || !tick.isAfter(next.get().getValue()))) {
                    clock.at = tick;
                    ingest.onEvents(events.pollFirstEntry().getValue());
                } else if (next.isPresent() && !next.get().getValue().isAfter(w.to())) {
                    UUID id = next.get().getKey();
                    clock.at = due.remove(id);
                    analysis.analyze(id);
                    var inc = repository.find(id).orElseThrow();
                    assertThat(inc.analysisStatus()).as("%s %s: %s", capture.name(), id, inc.analysisError())
                            .isEqualTo(AnalysisStatus.DONE);
                    var answer = inc.analysis();
                    first.computeIfAbsent(id, key -> new Answer(clock.instant(), answer.topSuspect(),
                            answer.suspects().stream().map(Suspect::serviceSource).filter(Objects::nonNull).distinct().limit(3).toList(),
                            answer.diagnosis().kind().name(), answer.suspects().isEmpty() ? List.of() : answer.suspects().getFirst().reasons()));
                } else break;
            }
            // A stable problem event ID resolves simultaneous starts independently of random DB/incident UUIDs.
            var episodes = repository.findAll().stream().filter(i -> i.problemEventIds().stream().anyMatch(w.events()::contains))
                    .sorted(Comparator.comparing(Incident::startedAt).thenComparingLong(Incident::problemEventId))
                    .map(i -> new Episode(i.problemEventId(), i.startedAt(), i.problemEventIds(), first.get(i.id()), i.analysisError())).toList();
            results.add(new Result(w.id(), episodes));
        }
        return results;
    }

    private static final class ReplayClock extends Clock {
        private Instant at = Instant.EPOCH;
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(at, zone); }
        @Override public Instant instant() { return at; }
    }
}
