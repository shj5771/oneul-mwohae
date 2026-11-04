package com.oneulmwohae.source.tourapi;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 서비스 키가 설정돼 있을 때만 TourAPI 관련 빈을 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${oneulmwohae.tourapi.service-key:}'.isBlank()")
public class TourApiConfig {

    @Bean
    TourApiClient tourApiClient(TourApiProperties properties) {
        return new HttpTourApiClient(properties);
    }

    @Bean
    TourApiSource tourApiSource(TourApiClient client, TourApiProperties properties, Clock clock) {
        return new TourApiSource(client, properties, clock);
    }

    @Bean
    PlaceCatalogSync placeCatalogSync(TourApiClient client, TourApiProperties properties,
                                      NamedParameterJdbcTemplate jdbc, Clock clock,
                                      PlatformTransactionManager txManager) {
        return new PlaceCatalogSync(client, properties, jdbc, clock, new TransactionTemplate(txManager));
    }
}
