package com.ddeoliboard.collect;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ddeoli.collection")
public record CollectionProperties(
        boolean enabled,
        String cron,
        double minFetchRatio,
        int baselineRuns
) {
}
