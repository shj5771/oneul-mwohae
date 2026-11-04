package com.oneulmwohae.source.myrealtrip;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 마이리얼트립은 판매 마감일을 따로 주지 않고 상품명에 적는다. 거기서 마감일을 읽는다.
 * <pre>
 *   롯데월드 어드벤처 부산 (~26/12/06)        → 2026-12-06   (연도가 있는 종료일)
 *   센텀 스파랜드 입장권(11/1~11/30)          → 11/30        (유효기간)
 *   [11/22 부산출발] 나가사키 크루즈           → 11/22        (출발일)
 *   아르떼뮤지엄 입장권(7/4~)                 → 없음          (종료일 없음)
 * </pre>
 * 연도가 없으면 오늘과 가장 가까운 연도로 본다. 11월에 "2/11 출발"이면 내년, "10/11 출발"이면 올해(이미 지남).
 * 판매처가 기간이 지난 상품을 내리지 않고 두는 경우가 있어서, 지난 마감일도 그대로 돌려준다(피드에서 걸러짐).
 */
final class TitleDeadline {

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");

    /** ~26/12/06 */
    private static final Pattern END_WITH_YEAR = Pattern.compile("~\\s*(\\d{2})[/.](\\d{1,2})[/.](\\d{1,2})");
    /** 11/1~11/30 */
    private static final Pattern RANGE = Pattern.compile("(\\d{1,2})/(\\d{1,2})\\s*~\\s*(\\d{1,2})/(\\d{1,2})(?![/\\d])");
    /** 11/22 부산출발, 9/25 출발 */
    private static final Pattern DEPARTURE = Pattern.compile("(?<![\\d/])(\\d{1,2})/(\\d{1,2})\\s*\\S{0,6}출발");

    private TitleDeadline() {
    }

    /** 마감 시각 = 마감일 다음 날 0시(KST). */
    static Optional<Instant> parse(String title, LocalDate today) {
        if (title == null) {
            return Optional.empty();
        }
        return parseDate(title, today).map(d -> d.plusDays(1).atStartOfDay(KST).toInstant());
    }

    static Optional<LocalDate> parseDate(String title, LocalDate today) {
        Matcher m = END_WITH_YEAR.matcher(title);
        if (m.find()) {
            return date(2000 + num(m, 1), num(m, 2), num(m, 3));
        }
        m = RANGE.matcher(title);
        if (m.find()) {
            Optional<LocalDate> start = nearest(num(m, 1), num(m, 2), today);
            if (start.isEmpty()) {
                return Optional.empty();
            }
            // 종료일은 시작일 이후 중 가장 가까운 날짜 (12/20~1/10 처럼 해를 넘기는 경우)
            Optional<LocalDate> end = date(start.get().getYear(), num(m, 3), num(m, 4));
            return end.map(e -> e.isBefore(start.get()) ? e.plusYears(1) : e);
        }
        m = DEPARTURE.matcher(title);
        if (m.find()) {
            return nearest(num(m, 1), num(m, 2), today);
        }
        return Optional.empty();
    }

    /** 연도가 없는 월/일을 오늘과 가장 가까운 날짜로. */
    private static Optional<LocalDate> nearest(int month, int day, LocalDate today) {
        LocalDate best = null;
        for (int year = today.getYear() - 1; year <= today.getYear() + 1; year++) {
            Optional<LocalDate> d = date(year, month, day);
            if (d.isPresent() && (best == null
                    || Math.abs(ChronoUnit.DAYS.between(today, d.get())) < Math.abs(ChronoUnit.DAYS.between(today, best)))) {
                best = d.get();
            }
        }
        return Optional.ofNullable(best);
    }

    private static Optional<LocalDate> date(int year, int month, int day) {
        try {
            return Optional.of(LocalDate.of(year, month, day));
        } catch (DateTimeException e) {
            return Optional.empty();
        }
    }

    private static int num(Matcher m, int group) {
        return Integer.parseInt(m.group(group));
    }
}
