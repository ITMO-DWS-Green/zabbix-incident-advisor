package ru.itmo.advisor.app.incident;

import java.time.Instant;
import java.util.List;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.IncidentContext;
import ru.itmo.advisor.domain.model.ServiceGraph;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Catalog;
import ru.itmo.advisor.domain.port.ServiceGraphProvider.Input;

/** Откуда конвейер берёт данные для разбора. */
public interface ContextSource {
    Catalog catalog(Instant asOf, boolean historical);

    Input discover(Catalog catalog, Instant asOf, List<String> incidentHosts);

    default Input discover(Catalog catalog, Instant asOf, Incident incident) {
        return discover(catalog, asOf, incident.hostNames());
    }

    IncidentContext load(Incident incident, ServiceGraph graph, Instant now);

    default IncidentContext load(Incident incident, ServiceGraph graph, Instant now, List<Instant> boundaries) {
        return load(incident, graph, now);
    }
}
