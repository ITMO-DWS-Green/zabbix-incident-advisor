package ru.itmo.advisor.app.incident;

import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import ru.itmo.advisor.app.config.AdvisorProperties;
import ru.itmo.advisor.app.storage.AnalysisCommentRepository;
import ru.itmo.advisor.app.storage.AnalysisCommentRepository.Pending;
import ru.itmo.advisor.zabbix.ZabbixApi;
import ru.itmo.advisor.zabbix.model.Event;

@Component
public class AnalysisCommentDelivery {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisCommentDelivery.class);
    private static final int BATCH_SIZE = 20;

    private final AnalysisCommentRepository comments;
    private final TransactionTemplate transactions;
    private final ZabbixApi zabbix;
    private final AdvisorProperties properties;

    public AnalysisCommentDelivery(AnalysisCommentRepository comments, TransactionTemplate transactions,
                                   ZabbixApi zabbix, AdvisorProperties properties) {
        this.comments = comments;
        this.transactions = transactions;
        this.zabbix = zabbix;
        this.properties = properties;
    }

    @Scheduled(fixedDelayString = "${advisor.comments.poll-interval:5000}",
            initialDelayString = "${advisor.comments.poll-interval:5000}",
            scheduler = "analysisCommentScheduler")
    public void retryDue() {
        deliver(null);
    }

    public void deliver(UUID incidentId) {
        if (!properties.zabbix().comment()) {
            return;
        }
        for (UUID id : comments.due(incidentId, BATCH_SIZE)) {
            // Hold one row lock through reconciliation and publication, including across replicas.
            boolean stop = Boolean.FALSE.equals(transactions.execute(status ->
                    comments.lockDue(id).map(this::publish).orElse(true)));
            if (stop) {
                return;
            }
        }
    }

    // UUID появляется при записи в очередь, но длина его текстового представления постоянна.
    static final int BODY_LIMIT = ZabbixApi.COMMENT_LIMIT - marker(new UUID(0, 0)).length();

    static String marker(UUID id) {
        return AnalysisService.COMMENT_PREFIX + "[delivery:" + id + "] ";
    }

    private boolean publish(Pending comment) {
        String eventId = Long.toString(comment.eventId());
        String marker = marker(comment.id());
        try {
            List<Event> events = zabbix.events(List.of(eventId));
            Event event = events.stream().filter(e -> eventId.equals(e.eventid())).findFirst()
                    .orElseThrow(() -> new IllegalStateException("Zabbix не вернул событие " + eventId));
            if (event.acknowledges().stream()
                    .noneMatch(ack -> ack.message() != null && ack.message().startsWith(marker))) {
                zabbix.comment(eventId, marker + comment.body());
            }
        } catch (RuntimeException ex) {
            long delay = Math.min(300, 10L << Math.min(comment.attempts(), 5));
            comments.retry(comment.id(), delay);
            LOG.warn("Комментарий {} к событию {} отложен на {} с: {}",
                    comment.id(), eventId, delay, ex.getMessage());
            return false;
        }
        comments.delivered(comment.id());
        return true;
    }
}
