package ru.itmo.advisor.app.incident;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Call;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Span;

/** Разбирает адресный формат test-server и плоские JSON-записи клиентских вызовов/span. */
final class GraphLogReader {
    private static final Pattern DOWNSTREAM = Pattern.compile(
            "\\bdownstream\\s+([^\\s]{1,255})\\s+(?:responded\\s+\\d{3}|unreachable|timed out)\\b");
    private final ObjectMapper json;
    final List<Call> calls = new ArrayList<>();
    final List<Span> spans = new ArrayList<>();

    GraphLogReader(ObjectMapper json) {
        this.json = json;
    }

    void read(String host, String itemId, Instant time, String line) {
        if (line == null || line.isBlank()) {
            return;
        }
        if (!line.stripLeading().startsWith("{")) {
            Matcher m = DOWNSTREAM.matcher(line);
            if (m.find()) {
                calls.add(new Call(host, m.group(1), time, itemId));
            }
            return;
        }
        JsonNode node;
        try {
            node = json.readTree(line);
        } catch (JsonProcessingException e) {
            return;
        }
        String owner = field(node, "service.name");
        if (owner != null && !owner.equals(host)) {
            return;
        }
        String target = field(node, "downstream.service");
        if (target == null && ("client.call".equals(field(node, "event"))
                || "CLIENT".equalsIgnoreCase(field(node, "span.kind")))) {
            target = field(node, "peer.service");
            if (target == null) {
                target = field(node, "server.address");
            }
        }
        if (target != null) {
            calls.add(new Call(host, target, time, itemId));
        }
        String traceId = field(node, "traceId");
        String spanId = field(node, "spanId");
        if (traceId != null && spanId != null) {
            spans.add(new Span(host, traceId, spanId, field(node, "parentSpanId"), time, itemId));
        }
    }

    private static String field(JsonNode node, String key) {
        JsonNode value = node.get(key);
        if (value == null || !value.isTextual()) {
            return null;
        }
        String text = value.textValue().trim();
        return text.isEmpty() || text.length() > 255 ? null : text;
    }
}
