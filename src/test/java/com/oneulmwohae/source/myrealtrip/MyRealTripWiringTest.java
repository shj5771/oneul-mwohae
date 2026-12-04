package com.oneulmwohae.source.myrealtrip;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.batch.core.job.Job;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

import com.oneulmwohae.TestcontainersConfig;

/**
 * API 키가 있고 스케줄 수집이 켜진 운영과 같은 조건으로 앱이 뜨는지 본다.
 * 다른 통합 테스트는 키 없이 수집을 끄고 돌아서 이 구성(Job 등록, cron 해석, 시작 시 정리)을 지나가지 않는다.
 * 실제 호출은 하지 않는다 — 수집 시각이 아니고 run-on-startup 도 꺼져 있다.
 */
@SpringBootTest(properties = {
        "oneulmwohae.myrealtrip.api-key=test",
        "oneulmwohae.collection.enabled=true",
        "oneulmwohae.collection.run-on-startup=false",
        "oneulmwohae.matching.enabled=false"})
@Import(TestcontainersConfig.class)
class MyRealTripWiringTest {

    @Autowired ApplicationContext context;

    @Test
    void 수집_Job과_스케줄러가_등록되고_앱이_뜬다() {
        assertThat(context.getBean(Job.class).getName()).isEqualTo(MyRealTripCollectJob.NAME);
        assertThat(context.getBeansOfType(MyRealTripCollectScheduler.class)).hasSize(1);
        // 시작할 때 이미 한 번 돌았다. 중단된 실행이 없으니 정리할 것도 없다
        assertThat(context.getBean(MyRealTripCollectLauncher.class).recoverInterrupted()).isEmpty();
    }
}
