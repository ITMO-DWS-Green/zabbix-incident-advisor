package ru.itmo.advisor.app.incident;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import ru.itmo.advisor.analysis.explain.TemplateExplanationWriter;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.analysis.ranking.NoCauseSymptomPolicy;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.monitoring.AdvisorMetrics;
import ru.itmo.advisor.app.storage.GraphCatalogRepository;
import ru.itmo.advisor.domain.model.AnalysisResult;
import ru.itmo.advisor.domain.model.AnalysisStatus;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.port.LlmClient;
import ru.itmo.advisor.domain.port.ZabbixWriter;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.HostInfo;
import ru.itmo.advisor.zabbix.model.Host;
import ru.itmo.advisor.zabbix.model.HostRef;
import ru.itmo.advisor.zabbix.model.Item;
import ru.itmo.advisor.zabbix.model.Tag;

/** Re-runs the normal analysis pipeline against bounded, saved history without reusing the old diagnosis. */
class CapturedDiagnosticReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    record Input(String name, Map<String, List<String>> dependencies, List<CapturedItem> items, List<Case> cases) { }
    record CapturedItem(String itemid, String host, String name, String key, String units, int valueType) { }
    record Case(int id, List<String> expected, String firstTrigger, List<Entry> incidents) { }
    record Entry(Incident incident, Instant cutoff) { }
    record Output(String group, int id, List<String> expected, String firstTrigger, List<Replayed> incidents) { }
    record Replayed(String id, Instant startedAt, String triggerName, String top, AnalysisResult analysis) { }

    @Test
    @EnabledIfEnvironmentVariable(named = "ADVISOR_REPLAY_DIR", matches = ".+")
    void replayCapturedEpisodes() throws Exception {
        Path inputPath = Path.of(System.getenv("ADVISOR_REPLAY_DIR"));
        Path report = Path.of(System.getenv("ADVISOR_REPLAY_REPORT"));
        var out = new ArrayList<Output>();
        try (var manifests = Files.list(inputPath)) {
            for (Path manifest : manifests.filter(p -> p.getFileName().toString().startsWith("input-")).sorted().toList()) {
                var input = JSON.readValue(manifest.toFile(), Input.class);
                out.addAll(replay(input, inputPath.resolve("history-" + input.name() + ".jsonl.gz")));
            }
        }
        assertThat(out).isNotEmpty();
        JSON.writerWithDefaultPrettyPrinter().writeValue(report.toFile(), out);
    }

    private static List<Output> replay(Input input, Path history) throws Exception {
        var hostRows = input.dependencies().entrySet().stream().map(e -> new Host(e.getKey(), e.getKey(), e.getKey(),
                e.getValue().isEmpty() ? List.of() : List.of(new Tag("depends_on", String.join(",", e.getValue()))),
                List.of())).toList();
        var itemRows = input.items().stream().map(i -> new Item(i.itemid(), i.host(), i.name(), i.key(), i.valueType(),
                i.units(), List.of(), List.of(new HostRef(i.host(), i.host(), i.host())), null, null, 0, 0)).toList();
        var api = new RecordedZabbixApi(hostRows, itemRows, List.of(), history);
        var catalogs = mock(GraphCatalogRepository.class);
        var hosts = api.hosts().stream().map(h -> new HostInfo(h.host(), h.name(),
                h.tags().stream().map(t -> new ru.itmo.advisor.domain.model.Tag(t.tag(), t.value())).toList(), List.of(),
                h.hostid(), List.of())).toList();
        when(catalogs.at(any())).thenAnswer(call -> Optional.of(new Catalog(call.getArgument(0), hosts)));
        when(catalogs.record(any(), any())).thenAnswer(call -> new Catalog(call.getArgument(0), call.getArgument(1)));
        var props = new AdvisorProperties(null, null, null, null, null, null);
        var source = new ZabbixContextSource(api, props, new ZabbixGraphDiscovery(api, catalogs, JSON));
        var repository = new InMemoryIncidentRepository();
        input.cases().stream().flatMap(c -> c.incidents().stream()).map(Entry::incident)
                .forEach(repository::createIfAbsent);
        var graphProvider = new TagServiceGraphProvider();
        var detector = new RobustDeviationDetector();
        var logs = new PatternLogEvidenceExtractor();
        var ranker = new GraphEvidenceRanker();
        var writer = new TemplateExplanationWriter(mock(LlmClient.class));
        var zabbixWriter = mock(ZabbixWriter.class);
        List<Output> out = new ArrayList<>();
        for (Case c : input.cases()) {
            List<Replayed> results = new ArrayList<>();
            for (Entry entry : c.incidents().stream().sorted(Comparator.comparing(Entry::cutoff)).toList()) {
                Incident incident = entry.incident();
                var service = new AnalysisService(repository, source, graphProvider, detector, logs, ranker, writer,
                        new NoCauseSymptomPolicy(), zabbixWriter, props, Clock.fixed(entry.cutoff(), ZoneOffset.UTC),
                        mock(AnalysisCommentDelivery.class), mock(AdvisorMetrics.class));
                service.analyze(incident.id());
                var analyzed = repository.find(incident.id()).orElseThrow();
                assertThat(analyzed.analysisStatus()).as("%s %s: %s", input.name(), c.id(), analyzed.analysisError())
                        .isEqualTo(AnalysisStatus.DONE);
                results.add(new Replayed(incident.id().toString(), incident.startedAt(), incident.triggerName(),
                        analyzed.analysis().topSuspect(), analyzed.analysis()));
            }
            out.add(new Output(input.name(), c.id(), c.expected(), c.firstTrigger(), results));
        }
        return out;
    }

}
