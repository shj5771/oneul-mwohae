package com.jumaldeal.collect;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "jumaldeal.collection")
public record CollectionProperties(
        boolean enabled,
        String cron,
        double minFetchRatio,
        int baselineRuns
) {
}
