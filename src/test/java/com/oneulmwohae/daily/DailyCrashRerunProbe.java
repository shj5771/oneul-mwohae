package com.oneulmwohae.daily;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import com.oneulmwohae.IntegrationTest;
import com.oneulmwohae.collect.CollectionScheduler;
import com.zaxxer.hikari.HikariDataSource;

/**
 * "배치가 비정상 종료된 뒤 다시 돌리면 맞는가"를 모든 커밋 경계에서 확인한다. 평소 테스트에서는 돌지 않는다:
 * {@code CRASH_PROBE=1 ./gradlew test --tests '*DailyCrashRerunProbe*' -i}
 *
 * <ol>
 *   <li>죽지 않는 실행 한 번으로 상품 일일 기록이 남기는 쓰기 커밋을 전부 센다 (K개)</li>
 *   <li>커밋마다 "직전에 죽음"(그 트랜잭션은 롤백)과 "직후에 죽음" 두 번씩, 실제 앱 프로세스를 띄워 그 지점에서
 *       {@code Runtime.halt} 로 죽인다 (kill -9 와 같다: 종료 훅·finally 없음)</li>
 *   <li>죽어 있는 동안 세상이 바뀐다: 판매 종료 약 30건, 새 상품 20건 (수집은 배치와 상관없이 돈다)</li>
 *   <li>앱을 새 프로세스로 다시 띄우고 같은 날짜를 한 번 더 부른다 (다음 스케줄 또는 운영자의 재실행)</li>
 *   <li>그날 기록을 "죽지 않고 한 번에 끝났다면 남았을 기록"과 행 단위로 비교한다.
 *       기대값 = 죽기 전에 대상이 고정됐으면 그 목록, 아니면 다시 돌 때의 판매 중 목록</li>
 * </ol>
 */
@IntegrationTest
@EnabledIfEnvironmentVariable(named = "CRASH_PROBE", matches = ".+")
class DailyCrashRerunProbe {

    private static final Logger log = LoggerFactory.getLogger(DailyCrashRerunProbe.class);
    /** 판매 중 2,250건 → 청크 1,000 으로 세 청크 */
    private static final int LISTINGS = 2_500;
    /** 운영처럼 '오늘' 기록. 앱이 다시 뜰 때 오늘 것만 이어 가므로 */
    private static final LocalDate DAY = LocalDate.now(ZoneId.of(CollectionScheduler.ZONE));

    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource dataSource;

    record Child(int exit, List<String> commits, String result, List<String> tail) {
    }

    record Trial(int commit, String when, String outcome, String result) {
        boolean ok() {
            return outcome.equals("맞음");
        }
    }

    @Test
    void 모든_커밋_경계에서_죽이고_다시_돌려도_한_번에_끝난_결과와_같다() throws Exception {
        HikariDataSource db = dataSource.unwrap(HikariDataSource.class);
        Instant started = Instant.now();

        reset();
        List<Long> active = activeIds();
        Child calibration = child(db, "crash", 0, "after");
        assertThat(calibration.result()).as(String.join("\n", calibration.tail())).isEqualTo("COMPLETED");
        assertThat(recorded()).isEqualTo(active);
        List<String> labels = calibration.commits();
        // 대상 고정(작업 표에 INSERT)이 몇 번째 커밋인가. 그 커밋을 지나 죽었으면 기준은 그때의 판매 중 목록이다
        int fixCommit = 1 + labels.stream().map(l -> l.contains("INSERT listing_daily_target")).toList().indexOf(true);
        log.info("쓰기 커밋 {}개:\n{}", labels.size(), String.join("\n", labels));

        List<Trial> trials = new ArrayList<>();
        for (int n = 1; n <= labels.size(); n++) {
            for (String when : List.of("before", "after")) {
                reset();
                Child crashed = child(db, "crash", n, when);
                if (crashed.exit() != 137) {
                    trials.add(new Trial(n, when, "죽지 않음 (exit " + crashed.exit() + ")", crashed.result()));
                    continue;
                }
                boolean fixedBeforeCrash = when.equals("after") ? n >= fixCommit : n > fixCommit;
                changeWorld();
                List<Long> expected = fixedBeforeCrash ? active : activeIds();
                Child restarted = child(db, "restart", 0, "after");
                Trial trial = new Trial(n, when, judge(expected), restarted.result());
                trials.add(trial);
                log.info("커밋 {} {} → {} ({})", n, when.equals("before") ? "직전" : "직후", trial.outcome(), trial.result());
            }
        }

        String report = report(labels, trials, Duration.between(started, Instant.now()));
        Path out = Path.of("build", "reports", "daily-crash-rerun.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, report);
        log.info("\n{}", report);
    }

    private String judge(List<Long> expected) {
        List<Long> got = recorded();
        String status = lastStatus();
        if (got.equals(expected) && "COMPLETED".equals(status)) return "맞음";

        List<String> parts = new ArrayList<>();
        if (status == null) {
            Integer orphans = jdbc.queryForObject("""
                    SELECT count(*) FROM batch_job_instance i
                     WHERE i.job_name = ? AND NOT EXISTS
                           (SELECT 1 FROM batch_job_execution e WHERE e.job_instance_id = i.job_instance_id)""",
                    Integer.class, ListingDailyJob.NAME);
            parts.add(orphans != null && orphans > 0 ? "실행 기록 없는 JobInstance만 남음" : "실행 기록 없음");
        } else {
            parts.add("상태 " + status);
        }
        Set<Long> want = new HashSet<>(expected);
        Set<Long> have = new HashSet<>(got);
        long missing = expected.stream().filter(id -> !have.contains(id)).count();
        long extra = got.stream().filter(id -> !want.contains(id)).count();
        parts.add("기록 " + got.size() + "/" + expected.size());
        if (missing > 0) parts.add("누락 " + missing);
        if (extra > 0) parts.add("기준 밖 상품 " + extra);
        if (got.size() != have.size()) parts.add("중복 " + (got.size() - have.size()));
        return String.join(", ", parts);
    }

    private String report(List<String> labels, List<Trial> trials, Duration took) {
        Map<String, String> cells = new LinkedHashMap<>();
        for (Trial t : trials) cells.put(t.commit() + t.when(), t.outcome());
        StringBuilder sb = new StringBuilder();
        long ok = trials.stream().filter(Trial::ok).count();
        sb.append("상품 ").append(LISTINGS).append("건(판매 중 90%), 청크 1,000. 쓰기 커밋 ").append(labels.size())
                .append("개 × 직전/직후 = ").append(trials.size()).append("번 죽임 → 다시 돌린 결과가 맞음 ")
                .append(ok).append("/").append(trials.size()).append(" (").append(took.toSeconds()).append("초)\n\n");
        sb.append("| # | 그 커밋이 남기는 것 | 직전에 죽음 | 직후에 죽음 |\n|---|---|---|---|\n");
        for (int n = 1; n <= labels.size(); n++) {
            String label = labels.get(n - 1).replaceFirst("^COMMIT \\d+ ", "");
            sb.append("| ").append(n).append(" | ").append(label).append(" | ")
                    .append(cells.getOrDefault(n + "before", "-")).append(" | ")
                    .append(cells.getOrDefault(n + "after", "-")).append(" |\n");
        }
        Map<String, Long> byOutcome = trials.stream().collect(Collectors.groupingBy(Trial::outcome,
                LinkedHashMap::new, Collectors.counting()));
        sb.append("\n결과별: ").append(byOutcome).append('\n');
        return sb.toString();
    }

    private Child child(HikariDataSource db, String mode, int crashAt, String when) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("probe.classpath", System.getProperty("java.class.path"));
        Process process = new ProcessBuilder(java, "-Xshare:auto", "-cp", classpath,
                "-Dcrash.commit=" + crashAt, "-Dcrash.when=" + when,
                DailyCrashChild.class.getName(), mode, db.getJdbcUrl(), db.getUsername(), db.getPassword(), DAY.toString())
                .redirectErrorStream(true)
                .start();
        List<String> commits = new ArrayList<>();
        List<String> tail = new ArrayList<>();
        String result = null;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.startsWith("COMMIT ")) commits.add(line);
                if (line.startsWith("RESULT ")) result = line.substring("RESULT ".length());
                tail.add(line);
                if (tail.size() > 40) tail.removeFirst();
            }
        }
        if (!process.waitFor(3, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IllegalStateException("자식 프로세스가 끝나지 않음\n" + String.join("\n", tail));
        }
        return new Child(process.exitValue(), commits, result, tail);
    }

    private void reset() {
        List<String> tables = jdbc.queryForList("""
                SELECT quote_ident(tablename) FROM pg_tables
                 WHERE schemaname = 'public' AND tablename NOT IN ('flyway_schema_history', 'spatial_ref_sys')""",
                String.class);
        jdbc.execute("TRUNCATE " + String.join(", ", tables) + " RESTART IDENTITY CASCADE");
        jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'P' || g, '상품 ' || g, 'https://example.com/p/' || g, 'TICKET', 10000,
                       CASE WHEN g % 10 = 0 THEN 'EXPIRED' ELSE 'ACTIVE' END, md5(g::text), now(), now(), now()
                  FROM generate_series(1, ?) g""", LISTINGS);
    }

    /** 배치가 죽어 있는 동안 수집이 바꾸는 것: 판매 종료와 새 상품 */
    private void changeWorld() {
        jdbc.update("UPDATE listing SET status = 'EXPIRED' WHERE status = 'ACTIVE' AND id % 75 = 1");
        jdbc.update("""
                INSERT INTO listing (source, external_id, title, url, category, price, status, content_hash,
                                     first_seen_at, last_seen_at, updated_at)
                SELECT 'FRIP', 'N' || g, '새 상품 ' || g, 'https://example.com/n/' || g, 'TICKET', 10000, 'ACTIVE',
                       md5('n' || g), now(), now(), now() FROM generate_series(1, 20) g""");
    }

    private List<Long> activeIds() {
        return jdbc.queryForList("SELECT id FROM listing WHERE status = 'ACTIVE' ORDER BY id", Long.class);
    }

    private List<Long> recorded() {
        return jdbc.queryForList("SELECT listing_id FROM listing_daily WHERE day = ? ORDER BY listing_id", Long.class,
                Date.valueOf(DAY));
    }

    private String lastStatus() {
        List<String> statuses = jdbc.queryForList("""
                SELECT e.status FROM batch_job_execution e
                  JOIN batch_job_instance i ON i.job_instance_id = e.job_instance_id
                  JOIN batch_job_execution_params p ON p.job_execution_id = e.job_execution_id
                 WHERE i.job_name = ? AND p.parameter_name = 'day' AND p.parameter_value = ?
                 ORDER BY e.job_execution_id DESC LIMIT 1""", String.class, ListingDailyJob.NAME, DAY.toString());
        return statuses.isEmpty() ? null : statuses.getFirst();
    }
}
