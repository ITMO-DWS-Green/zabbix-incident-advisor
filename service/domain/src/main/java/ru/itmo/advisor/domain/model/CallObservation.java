package ru.itmo.advisor.domain.model;

import java.time.Instant;
import java.util.List;

/** Evidence reflects what the caller saw, including explicit successful calls. */
public record CallObservation(String caller, String endpoint, List<Target> targets,
                              Instant firstSeen, Instant lastSeen, Kind kind, Quality quality, String itemId,
                              GraphSnapshot.Source edgeSource, boolean independentEdge) {
    public enum Kind { SUCCESS, SERVER_ERROR, CLIENT_ERROR, TIMEOUT, UNREACHABLE }
    public enum Quality { CORROBORATING, EXPLICIT_FAILURE, CONTEXT, UNRESOLVED }
    public record Target(String host, List<String> sources) { }
}
