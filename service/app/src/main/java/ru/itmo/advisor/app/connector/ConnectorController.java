package ru.itmo.advisor.app.connector;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.incident.IncidentService;
import ru.itmo.advisor.domain.model.ItemValue;
import ru.itmo.advisor.domain.model.ZabbixEvent;
import ru.itmo.advisor.domain.port.ValueStreamProcessor;

/**
 * Приём от коннекторов Zabbix. Zabbix ждёт 200–204, иначе повторяет отправку.
 * Коннекторы создаёт setup: события → {@code /events}, значения элементов с тегом {@code advisor} → {@code /values}.
 */
@RestController
@RequestMapping("/zabbix/connector")
public class ConnectorController {

    private final NdjsonParser parser;
    private final IncidentService incidents;
    private final List<ValueStreamProcessor> processors;
    private final Executor valueExecutor;

    public ConnectorController(NdjsonParser parser, IncidentService incidents, List<ValueStreamProcessor> processors,
                               @Qualifier("valueStreamExecutor") Executor valueExecutor) {
        this.parser = parser;
        this.incidents = incidents;
        this.processors = processors;
        this.valueExecutor = valueExecutor;
    }

    @PostMapping("/events")
    public ResponseEntity<Void> events(@RequestBody(required = false) String body) {
        List<ZabbixEvent> events = parser.parse(body, ZabbixEvent.class);
        incidents.onEvents(events);
        return ResponseEntity.ok().build();
    }

    @PostMapping("/values")
    public CompletableFuture<ResponseEntity<Void>> values(@RequestBody(required = false) String body) {
        try {
            return CompletableFuture.supplyAsync(() -> {
                var values = parser.parse(body, ItemValue.class);
                processors.forEach(processor -> processor.onValues(values));
                return ResponseEntity.ok().build();
            }, valueExecutor);
        } catch (RejectedExecutionException full) {
            return CompletableFuture.completedFuture(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build());
        }
    }
}
