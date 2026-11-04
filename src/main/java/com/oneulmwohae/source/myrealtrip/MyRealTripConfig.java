package com.oneulmwohae.source.myrealtrip;

import java.time.Clock;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** API 키가 설정돼 있을 때만 마이리얼트립 소스를 등록한다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnExpression("!'${oneulmwohae.myrealtrip.api-key:}'.isBlank()")
public class MyRealTripConfig {

    @Bean
    MyRealTripSource myRealTripSource(MyRealTripProperties properties, Clock clock) {
        return new MyRealTripSource(new HttpMcpClient(properties), properties, Sleeper.REAL, clock);
    }
}
