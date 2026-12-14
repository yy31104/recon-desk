package dev.recondesk;

import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/cases/{id}")
class ReviewController {
    private final ReviewService reviews;
    private final ReviewHistoryReader history;

    ReviewController(ReviewService reviews, ReviewHistoryReader history) {
        this.reviews = reviews;
        this.history = history;
    }

    @PostMapping(value = "/claim", consumes = MediaType.APPLICATION_JSON_VALUE)
    CaseSummary claim(@PathVariable UUID id, @Valid @RequestBody ReviewService.Claim request) {
        return reviews.claimCase(Operator.current(), id, request);
    }

    @PostMapping(value = "/decisions", consumes = MediaType.APPLICATION_JSON_VALUE)
    CaseSummary decide(@PathVariable UUID id, @Valid @RequestBody ReviewService.Decide request) {
        return reviews.makeDecision(Operator.current(), id, request);
    }

    @GetMapping("/history")
    List<ReviewHistoryReader.Event> history(@PathVariable UUID id) {
        return history.findHistory(Operator.current().workspace(), id);
    }
}
