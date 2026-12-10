package ru.itmo.advisor.app.api;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.tuning.TriggerTuningService;
import ru.itmo.advisor.zabbix.ZabbixApiException;

@RestController
@RequestMapping("/api/trigger-tuning")
public class TriggerTuningController {
    private final TriggerTuningService tuning;
    private final SecurityFilter security;

    public TriggerTuningController(TriggerTuningService tuning, SecurityFilter security) {
        this.tuning = tuning;
        this.security = security;
    }

    public record Confirmation(@AssertTrue boolean confirmed, @NotNull UUID version) { }

    @GetMapping("/events/{eventId:[0-9]+}")
    public TriggerTuningService.Preview preview(@PathVariable String eventId) {
        return tuning.forEvent(eventId);
    }

    @PostMapping("/{triggerId:[0-9]+}/apply")
    public ResponseEntity<?> apply(@PathVariable String triggerId, @Valid @RequestBody Confirmation confirmation,
                                   HttpServletRequest request) {
        if (!security.canTuneTrigger(request)) return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        if (!tuning.apply(triggerId, confirmation.version())) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Предложение изменилось или уже применяется. Рассчитайте его заново."));
        }
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ZabbixApiException.class)
    public ResponseEntity<?> upstreamError() {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Запрос к Zabbix не удался. Проверьте доступ и повторите расчёт."));
    }
}
