package com.oneulmwohae.collect;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param lookback 인하 기준가(최저가)를 찾는 기간
 * @param showFor  인하 표시를 유지하는 기간. 지나면 내린다
 */
@ConfigurationProperties(prefix = "oneulmwohae.price-drop")
public record PriceDropProperties(Duration lookback, Duration showFor) {
}
