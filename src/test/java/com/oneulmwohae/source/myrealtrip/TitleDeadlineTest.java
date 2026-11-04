package com.oneulmwohae.source.myrealtrip;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

class TitleDeadlineTest {

    static final LocalDate TODAY = LocalDate.of(2026, 11, 4);

    // 실제 마이리얼트립 부산 상품명 (2026-11-04 수집)
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            롯데월드 어드벤처 부산 (~26/12/06)                                   | 2026-12-06
            송도해상케이블카 왕복탑승권 11월(11/1~11/30)                          | 2026-11-30
            [상시] 키자니아 부산점 11월 예매권 (유효기간 : 11/1~11/30)              | 2026-11-30
            해운대 클럽디 오아시스/클럽디오아시스 통합권/스파 이용권 (11/1~12/18)     | 2026-12-18
            해운대 클럽디 오아시스 After3통합권+케이준샐러드 무료 (10/1~10/31)       | 2026-10-31
            [11/22 부산출발] 나가사키 2박 3일 크루즈 여행                          | 2026-11-22
            [10/11 부산출발] 사카이미나토 2박 3일 크루즈 여행                       | 2026-10-11
            [2/11 부산출발] 후쿠오카&벳푸 크루즈 4일                              | 2027-02-11
            [★9/25 부산출발★] 후쿠오카 2박 3일 크루즈 여행                        | 2026-09-25
            겨울 시즌권 (12/20~1/10)                                            | 2027-01-10
            """)
    void 상품명에서_마감일을_읽는다(String title, String expected) {
        assertThat(TitleDeadline.parseDate(title.strip(), TODAY)).contains(LocalDate.parse(expected.strip()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            [부산] 아르떼뮤지엄 입장권(7/4~)
            [당일~2박] 부산 일본 대마도 대아고속 씨플라워호 배편 (왕복 승선권)
            [부산/진구] 당일수령! 순은99.9 은점토 은반지 원데이클래스
            [특별세일]키위키즈랜드(부산아이랑가볼만한곳~!)
            [부산] 송도해상케이블카+EL16.52 PKG
            잘못된 날짜 (13/40~13/41)
            """)
    void 마감일이_없거나_읽을_수_없으면_비운다(String title) {
        assertThat(TitleDeadline.parseDate(title.strip(), TODAY)).isEmpty();
    }

    @Test
    void 마감_시각은_마감일_다음날_0시_KST() {
        assertThat(TitleDeadline.parse("입장권(11/1~11/30)", TODAY))
                .contains(Instant.parse("2026-11-30T15:00:00Z"));
    }
}
