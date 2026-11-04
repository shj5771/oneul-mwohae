package com.oneulmwohae.collect;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "oneulmwohae.collection")
public record CollectionProperties(
        boolean enabled,
        String cron,
        double minFetchRatio,
        int baselineRuns,
        boolean runOnStartup
) {
}
