package ru.itmo.advisor.app.api;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.shift.ShiftSummaryService;
import ru.itmo.advisor.zabbix.ZabbixApiException;

@RestController
public class ShiftSummaryController {
    private final ShiftSummaryService service;
    private final Clock clock;

    public ShiftSummaryController(ShiftSummaryService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    /** Обе выборки ограничивает PHP-прокси с учётом прав текущей сессии Zabbix. */
    public record VisibleEvents(List<Long> problems, List<Long> analyses) { }

    @GetMapping("/api/shift-summary/analysis-events")
    public ResponseEntity<?> analysisEvents(@RequestParam long from, @RequestParam long to) {
        if (!validWindow(from, to)) return invalidWindow();
        var ids = service.analysisEventIds(from, to);
        return ids.size() > 10000 ? tooMany() : ResponseEntity.ok(ids);
    }

    @PostMapping("/api/shift-summary")
    public ResponseEntity<?> read(@RequestParam long from, @RequestParam long to, @RequestBody VisibleEvents scope) {
        if (!validWindow(from, to)) return invalidWindow();
        if (scope.problems() == null || scope.analyses() == null) {
            return ResponseEntity.badRequest().build();
        }
        if (scope.problems().size() > 10000 || scope.analyses().size() > 10000) return tooMany();
        if (invalidIds(scope.problems()) || invalidIds(scope.analyses())) {
            return ResponseEntity.badRequest().body(Map.of("error", "Некорректный идентификатор события."));
        }
        return ResponseEntity.ok(service.read(from, to, scope.problems().stream().distinct().toList(),
                scope.analyses().stream().distinct().toList()));
    }

    private boolean validWindow(long from, long to) {
        return from >= 0 && to > from && to <= clock.instant().getEpochSecond();
    }

    private static boolean invalidIds(List<Long> ids) {
        return ids.stream().anyMatch(id -> id == null || id <= 0);
    }

    private static ResponseEntity<?> invalidWindow() {
        return ResponseEntity.badRequest().body(Map.of("error", "Проверьте начало и конец прошедшей смены."));
    }

    private static ResponseEntity<?> tooMany() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("error", "За этот период больше 10 000 событий. Выберите более короткий период."));
    }

    @ExceptionHandler(ZabbixApiException.class)
    public ResponseEntity<?> unavailable() {
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Не удалось получить историю проблем из Zabbix. Повторите запрос."));
    }
}
