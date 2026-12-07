package com.oneulmwohae;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.time.Instant;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;

/**
 * 통합 테스트 공통 설정. 모든 테스트가 같은 설정을 쓰게 해서 스프링 컨텍스트와 DB 컨테이너를 한 번만 띄운다.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = {"oneulmwohae.collection.enabled=false", "oneulmwohae.matching.enabled=false",
        "oneulmwohae.daily.enabled=false"})
@AutoConfigureMockMvc
@Import({TestcontainersConfig.class, IntegrationTest.ClockConfig.class})
public @interface IntegrationTest {

    @TestConfiguration(proxyBeanMethods = false)
    class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.parse("2026-11-04T00:00:00Z"));
        }
    }
}
