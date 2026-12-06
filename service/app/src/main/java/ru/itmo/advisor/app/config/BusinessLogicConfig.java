package ru.itmo.advisor.app.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import ru.itmo.advisor.analysis.evaluation.TimeOverlapEvaluator;
import ru.itmo.advisor.analysis.explain.TemplateExplanationWriter;
import ru.itmo.advisor.analysis.graph.LogServiceGraphProvider;
import ru.itmo.advisor.analysis.graph.TagServiceGraphProvider;
import ru.itmo.advisor.analysis.logs.PatternLogEvidenceExtractor;
import ru.itmo.advisor.analysis.metrics.RobustDeviationDetector;
import ru.itmo.advisor.analysis.ranking.GraphEvidenceRanker;
import ru.itmo.advisor.analysis.ranking.GraphWindowMergePolicy;
import ru.itmo.advisor.analysis.ranking.NoCauseSymptomPolicy;
import ru.itmo.advisor.analysis.ranking.ReviewCalibration;
import ru.itmo.advisor.analysis.stream.LogSignatureStore;
import ru.itmo.advisor.analysis.stream.NewLogSignatureProcessor;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor;
import ru.itmo.advisor.analysis.stream.MetricBaselineProcessor;
import ru.itmo.advisor.app.incident.ZabbixWriterImpl;
import ru.itmo.advisor.domain.port.CauseSymptomPolicy;
import ru.itmo.advisor.domain.port.ExplanationWriter;
import ru.itmo.advisor.domain.port.IncidentMergePolicy;
import ru.itmo.advisor.domain.port.LlmClient;
import ru.itmo.advisor.domain.port.LogEvidenceExtractor;
import ru.itmo.advisor.domain.port.MetricDeviationDetector;
import ru.itmo.advisor.domain.port.QualityEvaluator;
import ru.itmo.advisor.domain.port.ServiceGraphProvider;
import ru.itmo.advisor.domain.port.SuspectRanker;
import ru.itmo.advisor.domain.port.ValueStreamProcessor;

/**
 * ЕДИНСТВЕННОЕ место, где выбираются реализации бизнес-логики.
 * Написал свою реализацию в своём модуле analysis-* — поменяй одну строку здесь.
 */
@Configuration
public class BusinessLogicConfig {

    @Bean
    ServiceGraphProvider serviceGraphProvider() {
        return new LogServiceGraphProvider(new TagServiceGraphProvider());
    }

    @Bean
    MetricDeviationDetector metricDeviationDetector() {
        return new RobustDeviationDetector();
    }

    @Bean
    LogEvidenceExtractor logEvidenceExtractor() {
        return new PatternLogEvidenceExtractor();
    }

    @Bean
    SuspectRanker suspectRanker(ReviewCalibration calibration) {
        return new GraphEvidenceRanker(calibration);
    }

    @Bean
    CauseSymptomPolicy causeSymptomPolicy() {
        return new NoCauseSymptomPolicy();
    }

    @Bean
    IncidentMergePolicy incidentMergePolicy(AdvisorProperties props) {
        return new GraphWindowMergePolicy(props.incident().mergeWindow());
    }

    @Bean
    ExplanationWriter explanationWriter(LlmClient llm) {
        return new TemplateExplanationWriter(llm);
    }

    @Bean
    QualityEvaluator qualityEvaluator() {
        return new TimeOverlapEvaluator();
    }

    @Bean
    ValueStreamProcessor valueStreamProcessor(LogSignatureStore store) {
        return new NewLogSignatureProcessor(store);
    }

    @Bean
    ServiceAnomalyProcessor serviceAnomalyProcessor(Clock clock) {
        return new ServiceAnomalyProcessor(clock);
    }

    @Bean
    MetricBaselineProcessor metricBaselineProcessor(ZabbixWriterImpl zabbix) {
        return new MetricBaselineProcessor(zabbix::pushMetricReadings);
    }
}
