package ru.itmo.advisor.app.api;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import ru.itmo.advisor.app.config.SecurityFilter;
import ru.itmo.advisor.app.storage.ExpectedWindowRepository;
import ru.itmo.advisor.app.storage.ExpectedWindowRepository.Confirmed;
import ru.itmo.advisor.app.storage.ExpectedWindowRepository.Suggestion;

@RestController
@RequestMapping("/api/settings/expected-windows")
public class ExpectedWindowController {
    private final ExpectedWindowRepository windows;
    private final SecurityFilter security;

    public ExpectedWindowController(ExpectedWindowRepository windows, SecurityFilter security) {
        this.windows = windows;
        this.security = security;
    }

    @ModelAttribute
    void requireAdmin(HttpServletRequest request) {
        if (!security.canManageSettings(request)) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }

    public record Windows(List<Suggestion> suggestions, List<Confirmed> confirmed) { }

    @GetMapping
    public Windows list() {
        var active = windows.confirmed();
        Set<UUID> ids = active.stream().map(Confirmed::id).collect(Collectors.toSet());
        return new Windows(windows.suggestions().stream().filter(s -> !ids.contains(s.id())).toList(), active);
    }

    @PostMapping("/{id}/confirm")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void confirm(@PathVariable UUID id) {
        if (!windows.confirm(id)) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Предложение устарело");
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void revoke(@PathVariable UUID id) {
        windows.revoke(id);
    }
}
