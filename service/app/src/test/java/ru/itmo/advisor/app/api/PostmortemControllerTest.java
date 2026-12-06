package ru.itmo.advisor.app.api;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import ru.itmo.advisor.app.incident.AnalysisScheduler;
import ru.itmo.advisor.app.storage.FeedbackRepository;
import ru.itmo.advisor.app.storage.IncidentRepository;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.Problem;

class PostmortemControllerTest {
    @Test
    void requiresTheSameClosedIncidentWhoseEventsTheModuleRead() throws Exception {
        var incidents = mock(IncidentRepository.class);
        var mvc = MockMvcBuilders.standaloneSetup(new IncidentController(incidents, mock(FeedbackRepository.class),
                mock(AnalysisScheduler.class), Clock.systemUTC())).build();
        UUID id = UUID.randomUUID();
        var url = "/api/incidents/" + id + "/postmortem";
        var body = """
                {"revision":1,"history":[{"eventId":"91","complete":true,"entries":[
                    {"clock":"100","summary":"Иван · комментарий","message":"Проверили базу","type":"ACTION"}]}]}
                """;
        var request = post(url).contentType(MediaType.APPLICATION_JSON);
        mvc.perform(request.content(body)).andExpect(status().isNotFound());
        var problem = new Problem(91, "DB", 4, null, null, Instant.ofEpochSecond(50), null);
        when(incidents.find(id)).thenReturn(Optional.of(Incident.open(id, problem)));
        mvc.perform(request.content(body)).andExpect(status().isConflict());

        when(incidents.find(id)).thenReturn(Optional.of(Incident.open(id, problem.recoveredAt(Instant.ofEpochSecond(110)))));
        mvc.perform(request.content(body.replace("\"revision\":1", "\"revision\":2"))).andExpect(status().isConflict());
        mvc.perform(request.content(body.replace("\"91\"", "\"92\""))).andExpect(status().isConflict());
        mvc.perform(request.content(body)).andExpect(status().isOk())
                .andExpect(jsonPath("$.markdown").value(org.hamcrest.Matchers.containsString("Проверили базу")));
    }
}
