package com.oneulmwohae.daily;

import java.time.LocalDate;
import java.util.Map;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.oneulmwohae.OneulMwohaeApplication;

/**
 * {@link DailyCrashRerunProbe} 가 띄우는 자식 프로세스 = 운영 앱 하나. 실제 앱 설정 그대로 뜬다(웹만 끔).
 * <ul>
 *   <li>{@code crash} — 그 날짜 일일 기록을 돌리다가 {@link CommitCrasher} 가 정한 커밋에서 죽는다</li>
 *   <li>{@code restart} — 죽은 뒤 앱이 다시 뜬 상황. 앱 시작 때 하는 일(있다면 정리·이어 가기)을 그대로 한 뒤,
 *       운영에서처럼 그 날짜를 한 번 더 부른다 (다음 스케줄 또는 운영자의 재실행)</li>
 * </ul>
 * 마지막 줄에 {@code RESULT ...} 를 찍는다.
 */
public final class DailyCrashChild {

    public static void main(String[] args) {
        String mode = args[0];
        LocalDate day = LocalDate.parse(args[4]);
        // 기본 속성(.properties)은 application.yml 보다 우선순위가 낮아 덮어써진다. 시스템 속성으로 넣는다
        Map.of(
                "spring.datasource.url", args[1],
                "spring.datasource.username", args[2],
                "spring.datasource.password", args[3],
                "spring.main.banner-mode", "off",
                "logging.level.root", "WARN",
                "oneulmwohae.collection.enabled", "false",
                "oneulmwohae.matching.enabled", "false",
                // 스케줄러 빈은 띄우되(앱 시작 때 하는 일이 있으면 하도록) 정해진 시각 실행은 끈다
                "oneulmwohae.daily.enabled", "true",
                "oneulmwohae.daily.cron", "-").forEach(System::setProperty);
        ConfigurableApplicationContext ctx = new SpringApplicationBuilder(OneulMwohaeApplication.class)
                .web(WebApplicationType.NONE)
                .initializers(c -> c.getBeanFactory().addBeanPostProcessor(new CommitCrasher.PostProcessor()))
                .run();
        ListingDailyJob job = ctx.getBean(ListingDailyJob.class);
        String result;
        if ("crash".equals(mode)) CommitCrasher.arm();
        try {
            JobExecution execution = job.run(day);
            result = execution == null ? "NOT_RUN" : execution.getStatus().name();
        } catch (Exception e) {
            result = "EXCEPTION " + e.getClass().getSimpleName() + ": " + e.getMessage();
        } finally {
            CommitCrasher.disarm();
        }
        System.out.println("RESULT " + result);
        System.out.flush();
        ctx.close();
        System.exit(0);
    }
}
