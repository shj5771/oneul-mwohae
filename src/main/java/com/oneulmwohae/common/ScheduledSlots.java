package com.oneulmwohae.common;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

/**
 * 서버가 여러 대일 때 배치가 아닌 스케줄 작업이 회차마다 한 대에서만 돌게 한다.
 *
 * <p>cron 이 깨우면 각 서버가 "작업 이름 + 예정 시각" 한 줄을 넣어 본다. 기본 키가 같아서 한 대만 성공하고, 성공한 서버만 돈다.
 * <ul>
 *   <li>예정 시각은 실제로 깨어난 시각이 아니라 cron 이 정한 시각이다. 스케줄러 스레드가 다른 작업(37분짜리 수집)에 잡혀
 *       늦게 깨어난 서버도 같은 회차로 계산하므로 두 번 돌지 않는다. 서버끼리 시계가 조금 어긋나도 각자 자기 시계로 같은 예정 시각에 깬다</li>
 *   <li>잠금이 아니라 "회차 기록"이라 풀 일이 없다. 맡은 서버가 도중에 죽으면 그 회차는 건너뛰고 다음 회차에 다른 서버가 한다.
 *       이 작업들(TourAPI 수집 3시간마다, 장소 매칭 매시)은 다시 해도 결과가 같아서 한 회차를 놓쳐도 다음 회차가 메운다</li>
 *   <li>배치 Job 에는 쓰지 않는다. 배치는 실행 기록이 날짜마다 하나만 통과시키고, 죽은 실행은 진행 기록으로 판정해 이어 간다</li>
 * </ul>
 */
@Component
public class ScheduledSlots {

    private static final Logger log = LoggerFactory.getLogger(ScheduledSlots.class);
    /** 이 기간보다 오래된 회차 기록은 지운다 */
    private static final Duration KEEP = Duration.ofDays(30);
    /** 스케줄러가 예정 시각보다 아주 조금 일찍 깨어나도 그 회차로 보게 */
    private static final Duration EARLY_TOLERANCE = Duration.ofSeconds(5);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final String instanceId;

    public ScheduledSlots(JdbcTemplate jdbc, Clock clock,
                          @Value("${oneulmwohae.instance-id:${HOSTNAME:local}}") String instanceId) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.instanceId = instanceId;
    }

    public String instanceId() {
        return instanceId;
    }

    /**
     * 지금 회차를 이 서버가 맡는다.
     *
     * @param cron 그 작업의 cron (한국 시간). 예정 시각을 계산하는 데 쓴다
     * @return 이 서버가 맡았으면 true. 다른 서버가 먼저 맡았으면 false
     */
    public boolean claim(String task, String cron, ZoneId zone) {
        Instant slot = scheduledTime(CronExpression.parse(cron), ZonedDateTime.now(clock.withZone(zone)));
        int inserted = jdbc.update("""
                INSERT INTO scheduled_slot (task, slot, claimed_by) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING""", task, Timestamp.from(slot), instanceId);
        if (inserted == 0) {
            String owner = jdbc.queryForObject("SELECT claimed_by FROM scheduled_slot WHERE task = ? AND slot = ?",
                    String.class, task, Timestamp.from(slot));
            log.info("{} {} 회차는 {} 가 맡았다. 이 서버({})는 건너뛴다", task, slot, owner, instanceId);
            return false;
        }
        jdbc.update("DELETE FROM scheduled_slot WHERE slot < ?", Timestamp.from(clock.instant().minus(KEEP)));
        log.info("{} {} 회차를 이 서버({})가 맡았다", task, slot, instanceId);
        return true;
    }

    /** now 이전(조금 일찍 깨어난 경우 포함)에서 cron 이 가장 최근에 정한 예정 시각 */
    static Instant scheduledTime(CronExpression cron, ZonedDateTime now) {
        ZonedDateTime limit = now.plus(EARLY_TOLERANCE);
        ZonedDateTime last = null;
        for (ZonedDateTime t = cron.next(limit.minusDays(1)); t != null && !t.isAfter(limit); t = cron.next(t)) {
            last = t;
        }
        // 하루 안에 예정 시각이 없는 cron(주 1회 등)은 분 단위로 자른 지금을 회차로 쓴다
        return (last != null ? last : now.truncatedTo(ChronoUnit.MINUTES)).toInstant();
    }
}
