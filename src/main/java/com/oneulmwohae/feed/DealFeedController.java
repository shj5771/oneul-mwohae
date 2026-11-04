package com.oneulmwohae.feed;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.RestController;

import jakarta.validation.Valid;

@RestController
public class DealFeedController {

    private final DealFeedService feedService;

    public DealFeedController(DealFeedService feedService) {
        this.feedService = feedService;
    }

    @GetMapping("/api/deals")
    public FeedResponse deals(@Valid @ModelAttribute FeedRequest request) {
        return feedService.find(request);
    }
}
