package com.oneulmwohae.collect;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

import com.oneulmwohae.listing.SourceType;

@ConfigurationProperties(prefix = "oneulmwohae.collection")
public record CollectionProperties(
        boolean enabled,
        /** 기본 수집 주기 */
        String cron,
        /** 소스별 수집 주기. 호출 제한이 빡빡한 소스는 따로 늦춘다 */
        Map<SourceType, String> sourceCron,
        double minFetchRatio,
        int baselineRuns,
        boolean runOnStartup
) {

    public String cronFor(SourceType source) {
        if (sourceCron != null && sourceCron.containsKey(source)) {
            return sourceCron.get(source);
        }
        return cron;
    }
}
