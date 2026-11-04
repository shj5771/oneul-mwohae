package com.oneulmwohae.source.tourapi;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 서비스 키가 설정돼 있을 때만 TourAPI 소스를 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${oneulmwohae.tourapi.service-key:}'.isBlank()")
public class TourApiConfig {

    @Bean
    TourApiSource tourApiSource(TourApiProperties properties, Clock clock) {
        return new TourApiSource(new HttpTourApiClient(properties), properties, clock);
    }
}
