package ru.itmo.advisor.app.connector;

import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.itmo.advisor.analysis.stream.ServiceAnomalyProcessor;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.PushValue;

@Component
public final class AnomalyScorePublisher {
    private static final Logger LOG = LoggerFactory.getLogger(AnomalyScorePublisher.class);
    private final ServiceAnomalyProcessor processor;
    private final ZabbixApi zabbix;

    public AnomalyScorePublisher(ServiceAnomalyProcessor processor, ZabbixApi zabbix) {
        this.processor = processor;
        this.zabbix = zabbix;
    }

    @Scheduled(fixedDelay = 2000)
    public void publish() {
        var scores = processor.ready();
        if (scores.isEmpty()) return;
        List<PushValue> values = scores.stream().map(s -> new PushValue(null, s.host(),
                ServiceAnomalyProcessor.SCORE_KEY, Double.toString(s.value()), s.clock(), 0)).toList();
        var result = zabbix.push(values);
        if (result == null || !"success".equals(result.response()) || result.data() == null
                || result.data().size() != scores.size()) {
            throw new IllegalStateException("Incomplete history.push response for anomaly scores");
        }
        for (int i = 0; i < scores.size(); i++) {
            var entry = result.data().get(i);
            var score = scores.get(i);
            if (entry != null && entry.itemid() != null && entry.error() == null) {
                processor.acknowledge(score);
            } else {
                LOG.warn("history.push rejected anomaly score for {} at {}: {}", score.host(), score.clock(), entry);
            }
        }
    }
}
