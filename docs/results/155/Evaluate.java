import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import ru.itmo.advisor.analysis.evaluation.TimeOverlapEvaluator;
import ru.itmo.advisor.app.evaluation.EvaluationRun;
import ru.itmo.advisor.app.evaluation.EvaluationRunService;
import ru.itmo.advisor.domain.model.FaultLabel;
import ru.itmo.advisor.domain.model.Incident;
import ru.itmo.advisor.domain.model.TimeWindow;

// Offline reproduction, pinned to 8bd7572. Input is one whole window, not per-part scores.
public class Evaluate {
    record Inputs(Instant from, Instant to, List<FaultLabel> labels, List<EvaluationRun.IncidentInput> incidents) {}

    public static void main(String[] args) throws Exception {
        var mapper = new ObjectMapper().registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);
        Inputs input = mapper.readValue(System.in, Inputs.class);
        // Reuse the exact snapshot converter from the frozen build, including null sources.
        var convert = EvaluationRunService.class.getDeclaredMethod("toIncident", EvaluationRun.IncidentInput.class);
        convert.setAccessible(true);
        var incidents = new ArrayList<Incident>();
        for (var item : input.incidents()) {
            incidents.add((Incident) convert.invoke(null, item));
        }
        var result = new TimeOverlapEvaluator().evaluate(input.labels(), incidents,
                new TimeWindow(input.from(), input.to()));
        mapper.writeValue(System.out, result);
    }
}
