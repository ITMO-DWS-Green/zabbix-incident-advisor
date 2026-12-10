package ru.itmo.advisor.app.incident;

import ru.itmo.advisor.analysis.graph.LogServiceGraphProvider.Targets;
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
            "\\bdownstream\\s+([^\\s]{1,255})\\s+(?:responded\\s+(\\d{3})|(unreachable|timed out))\\b");
    enum Outcome { SUCCESS, SERVER_ERROR, CLIENT_ERROR, TIMEOUT, UNREACHABLE, UNKNOWN }
    record AddressedCall(String endpoint, Outcome outcome) { }

    private final ObjectMapper json;
    final List<Call> calls = new ArrayList<>();
    final List<Span> spans = new ArrayList<>();

    private final Targets targets;

    GraphLogReader(ObjectMapper json) {
        this(json, new Targets(List.of()));
    }

    GraphLogReader(ObjectMapper json, Targets targets) {
        this.json = json;
        this.targets = targets;
    }

    void read(String host, String itemId, Instant time, String line) {
        JsonNode node = structured(line);
        AddressedCall observed = addressed(host, line, node);
        if (observed != null) calls.add(new Call(host, observed.endpoint(), time, itemId));
        if (observed == null && node == null) {
            String peer = targets.peer(host, line);
            if (peer != null) calls.add(new Call(host, peer, time, itemId));
        }
        if (node == null || !ownedBy(node, host)) return;
        String traceId = field(node, "traceId");
        String spanId = field(node, "spanId");
        if (traceId != null && spanId != null) {
            spans.add(new Span(host, traceId, spanId, field(node, "parentSpanId"), time, itemId));
        }
    }

    AddressedCall addressed(String host, String line) {
        return addressed(host, line, structured(line));
    }

    private AddressedCall addressed(String host, String line, JsonNode node) {
        if (line == null || line.isBlank()) return null;
        if (!line.stripLeading().startsWith("{")) {
            Matcher m = DOWNSTREAM.matcher(line);
            if (!m.find()) return null;
            if (m.group(2) != null) return new AddressedCall(m.group(1), status(Integer.parseInt(m.group(2))));
            return new AddressedCall(m.group(1), "timed out".equals(m.group(3)) ? Outcome.TIMEOUT : Outcome.UNREACHABLE);
        }
        if (node == null || !ownedBy(node, host)) return null;
        String target = field(node, "downstream.service");
        if (target == null && ("client.call".equals(field(node, "event"))
                || "CLIENT".equalsIgnoreCase(field(node, "span.kind")))) {
            target = field(node, "peer.service");
            if (target == null) target = field(node, "server.address");
        }
        if (target == null) return null;
        int code = node.path("http.response.status_code").asInt(0);
        Outcome outcome = switch (java.util.Objects.toString(field(node, "error.type"), "")) {
            case "timeout", "SocketTimeoutException" -> Outcome.TIMEOUT;
            case "connect", "ConnectException", "UnknownHostException" -> Outcome.UNREACHABLE;
            default -> status(code);
        };
        return new AddressedCall(target, outcome);
    }

    private JsonNode structured(String line) {
        if (line == null || !line.stripLeading().startsWith("{")) return null;
        try {
            return json.readTree(line);
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static boolean ownedBy(JsonNode node, String host) {
        String owner = field(node, "service.name");
        return owner == null || owner.equals(host);
    }

    private static Outcome status(int code) {
        if (code >= 500 && code < 600) return Outcome.SERVER_ERROR;
        if (code >= 400 && code < 500) return Outcome.CLIENT_ERROR;
        if (code >= 200 && code < 400) return Outcome.SUCCESS;
        return Outcome.UNKNOWN;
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
