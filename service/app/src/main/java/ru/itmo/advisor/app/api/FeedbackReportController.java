package ru.itmo.advisor.app.api;

import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import ru.itmo.advisor.app.storage.FeedbackRepository;

@RestController
public class FeedbackReportController {
    private final FeedbackRepository feedback;

    public FeedbackReportController(FeedbackRepository feedback) {
        this.feedback = feedback;
    }

    @GetMapping("/api/evaluation/feedback/weekly")
    public List<FeedbackRepository.Week> weekly() {
        return feedback.weekly();
    }
}
