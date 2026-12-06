package ru.itmo.advisor.app.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.noise.NoisyTriggerService;
import ru.itmo.advisor.app.noise.TriggerSuggestion;
import ru.itmo.advisor.zabbix.ZabbixApiException;

@RestController
@RequestMapping("/api/noisy-triggers")
public class NoisyTriggerController {
    private static final Logger log = LoggerFactory.getLogger(NoisyTriggerController.class);
    private final NoisyTriggerService service;
    private final SecurityFilter security;

    public NoisyTriggerController(NoisyTriggerService service, SecurityFilter security) {
        this.service = service;
        this.security = security;
    }

    public record Apply(boolean confirmed, int shortMinutes, TriggerSuggestion suggestion) { }

    @GetMapping
    public ResponseEntity<?> list(@RequestParam(defaultValue = "5") int shortMinutes) {
        if (!validMinutes(shortMinutes)) {
            return ResponseEntity.badRequest().body(Map.of("error", "Укажите от 1 до 1440 минут."));
        }
        return ResponseEntity.ok(service.report(shortMinutes));
    }

    @PostMapping("/{id:[1-9][0-9]*}/apply")
    public ResponseEntity<?> apply(@PathVariable String id, @RequestBody Apply body, HttpServletRequest request) {
        if (!security.canManageTriggers(request)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        if (!body.confirmed() || body.suggestion() == null || !validMinutes(body.shortMinutes())) {
            return ResponseEntity.badRequest().body(Map.of("error", "Требуется подтверждение выбранного предложения."));
        }
        if (!service.apply(id, body.shortMinutes(), body.suggestion())) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error",
                    "Предложение устарело. Обновите рейтинг и проверьте правило ещё раз."));
        }
        return ResponseEntity.noContent().build();
    }

    @ExceptionHandler(ZabbixApiException.class)
    public ResponseEntity<?> unavailable(ZabbixApiException e) {
        log.warn("Ошибка Zabbix API при работе с шумными триггерами", e);
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error",
                "Не удалось выполнить запрос к Zabbix. Проверьте доступность API и права сервисной учётной записи."));
    }

    private static boolean validMinutes(int minutes) {
        return minutes >= 1 && minutes <= 1440;
    }
}
