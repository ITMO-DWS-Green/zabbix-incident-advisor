package ru.itmo.advisor.app.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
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
import ru.itmo.advisor.app.coverage.TriggerRecommendationService;
import ru.itmo.advisor.app.coverage.TriggerRecommendationService.Preview;
import ru.itmo.advisor.app.coverage.TriggerRecommendationService.Rule;
import ru.itmo.advisor.zabbix.ZabbixApiException;

@RestController
@RequestMapping("/api/coverage/items/{itemId:[1-9][0-9]*}")
public class TriggerRecommendationController {
    public record Confirmation(boolean confirmed, Rule rule) { }

    private final TriggerRecommendationService service;
    private final SecurityFilter security;

    public TriggerRecommendationController(TriggerRecommendationService service, SecurityFilter security) {
        this.service = service;
        this.security = security;
    }

    @GetMapping("/trigger-preview")
    public Preview preview(@PathVariable String itemId) {
        return service.preview(itemId);
    }

    @PostMapping("/create-trigger")
    public ResponseEntity<?> create(@PathVariable String itemId, @RequestBody Confirmation body,
                                    HttpServletRequest request) {
        if (!security.canManageTriggers(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", "Нет прав на создание триггера."));
        }
        if (!body.confirmed() || body.rule() == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "Подтвердите правило из предпросмотра."));
        }
        var id = service.create(itemId, body.rule());
        if (id.isEmpty()) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error",
                    "Предложение устарело или метрика уже покрыта. Обновите предпросмотр."));
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(Map.of("triggerId", id.get()));
    }

    @ExceptionHandler(ZabbixApiException.class)
    public ResponseEntity<?> zabbixError() {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error", "Ошибка запроса к Zabbix."));
    }
}
