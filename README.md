# 오늘 뭐해

"오늘 뭐 하지?" 할 때 켜는 앱. 부산 근처 체험·레저·테마파크 할인을 여러 플랫폼에서 모아 할인율·마감 임박 순으로 보여준다.

## 실행

```bash
docker compose up -d          # PostgreSQL 17 + PostGIS (db/Dockerfile로 직접 빌드)
# .env 에 TOURAPI_SERVICE_KEY=... (git 제외). 키가 없으면 TourAPI 소스는 등록되지 않는다
./gradlew bootRun --args='--oneulmwohae.collection.run-on-startup=true'   # 뜨자마자 한 번 수집
./gradlew test                # Testcontainers. compose 이미지(oneulmwohae-postgis:17)가 먼저 빌드돼 있어야 함
```

## 구조

```
DealSource (소스 어댑터, 소스당 1개)
   │  fetch() — 트랜잭션 밖 (네트워크 호출)
   ▼
CollectionService ── 실패하면 CollectionRun(FAILED)으로 기록하고 끝. 다른 소스는 영향 없음
   │
   ▼
ListingWriter (@Transactional)
   ├─ 검증 실패·중복 항목 건너뜀 (skipped_count)
   ├─ (source, external_id) 기준 upsert, content_hash가 같으면 UPDATE 생략
   ├─ 가격이 바뀐 경우에만 price_snapshot 추가
   └─ 수집량 검사 → SUCCESS면 이번에 안 보인 상품 만료 / SUSPICIOUS면 만료 생략
```

## 설계 결정

| 결정 | 이유 |
|---|---|
| DB는 PostgreSQL 하나 | 위치 검색(PostGIS), 제목 유사도(pg_trgm), 나중에 임베딩(pgvector)까지 DB 하나로 처리 |
| 스키마는 Flyway로 관리 | GiST/GIN 인덱스와 확장 설치는 JPA ddl-auto로 만들 수 없음 |
| fetch와 저장을 분리 | 외부 API가 느려도 DB 트랜잭션·커넥션을 잡고 있지 않게 |
| 수집량 급감 시 만료 생략 | 파서가 조용히 깨져 200건 중 5건만 가져오면, 나머지 195건이 전부 만료되는 사고를 막음. 기준은 최근 성공 5회 평균의 50% (`oneulmwohae.collection.*`) |
| 가격 이력은 바뀔 때만 저장 | 3시간마다 수집해도 행이 쌓이지 않음. 가짜 할인(할인 직전 정가 인상) 탐지의 원천 데이터 |

## 데이터 소스

| 소스 | 상태 | 주는 것 | 비고 |
|---|---|---|---|
| TourAPI (한국관광공사) | 연결됨 | 부산 레포츠 61건, 진행 중·예정 축제. 좌표·주소·이미지·행사 기간 | 가격 없음. 상품 링크가 없어서 카카오맵 링크로 대신함 |
| 마이리얼트립 | 다음 | 부산 투어·티켓 283개. 시작가·평점·링크 | 정가·좌표 없음 |

TourAPI 응답의 특이한 점과 대응:

- 키 오류 같은 응답은 `_type=json`을 줘도 XML로 온다 → JSON이 아니면 실패로 기록
- 0건이면 `items`가 `""`, 1건이면 `item`이 배열이 아니라 객체 → 둘 다 처리
- 네트워크 오류 메시지에 서비스 키가 든 URL이 그대로 들어감 → 오류를 감싸서 키가 로그나 DB에 남지 않게
- `totalCount`가 잘못 와도 호출 한도(하루 1,000건)를 다 쓰지 않도록 페이지 수 상한 20

## 피드 API

```
GET /api/deals?lat=35.1587&lng=129.1604&radiusKm=20&sort=DISTANCE&minDiscount=30&size=20&cursor=...
```

| 파라미터 | 설명 |
|---|---|
| `sort` | `DISCOUNT`(기본, 할인율 높은 순) / `ENDING_SOON`(마감 임박, 마감일 있는 상품만) / `DISTANCE`(가까운 순, lat·lng 필수) |
| `lat`, `lng`, `radiusKm` | 위치와 반경(최대 100km). 위치를 보내면 응답에 `distanceMeters` 가 붙는다 |
| `category`, `minDiscount` | 카테고리, 최소 할인율(%) |
| `size`, `cursor` | 페이지 크기(1~50, 기본 20), 이전 응답의 `nextCursor`. `nextCursor`가 null이면 마지막 페이지 |

| 결정 | 이유 |
|---|---|
| 할인율을 생성 컬럼(`discount_rate`)으로 저장 | 매 쿼리마다 계산하면 정렬에 인덱스를 못 씀. 계산식이 DB 한 곳에만 있어서 앱과 어긋날 일도 없음 |
| OFFSET 대신 키셋 커서 (`정렬키, id`) | 넘기는 도중 상품이 추가돼도 중복·누락 없음. 깊은 페이지도 느려지지 않음. 동점은 id로 순서 고정 |
| 커서에 정렬 종류 포함 | 할인율순 커서를 거리순에 쓰는 실수를 400으로 막음 |
| `location::geography` 식 인덱스 | 반경을 미터로 계산하려면 geography 캐스팅이 필요한데, 그러면 geometry 인덱스를 못 씀 |
| 정렬별 부분 인덱스 (`WHERE status='ACTIVE'`) | 피드에는 ACTIVE만 나오므로 만료 상품은 인덱스에서 뺌 |
| 피드 조회는 JPA 대신 SQL 직접 작성 | 조건 조합이 많고 PostGIS 함수가 필요함. 사용자 입력은 전부 바인딩 파라미터로만 들어감 |

## 알려진 한계

- 소스의 상품 수가 정말로 줄어든 경우(시즌 종료 등)에도 SUSPICIOUS로 남아 만료가 안 된다. 지금은 사람이 수집 기록(collection_run)을 보고 판단해야 한다.
- 판매 기간이 지난 상품은 피드 조회 시 걸러낼 뿐, 상태를 EXPIRED로 바꾸지는 않는다.
- 거리순 커서 조건은 계산된 거리로 비교해서, 반경 없이 거리순으로 조회하면 인덱스를 타지 않는다. 데이터가 쌓이면 EXPLAIN으로 측정한 뒤 KNN(`<->`) 정렬로 바꿀지 판단할 것.
- 같은 상품이 여러 소스에 있으면 피드에 중복으로 나온다 (동일상품 매칭 전).

## 다음 단계

1. 소스 어댑터: 마이리얼트립 (MCP 응답 파싱, 매일 가격 기록으로 가격 인하 직접 계산), 프립 (약관 확인 후)
2. 동일상품 매칭: pg_trgm 유사도 + 거리 조건, 직접 만든 라벨 데이터로 정밀도/재현율 측정
3. 피드 성능 측정: 더미 데이터 수십만 건으로 EXPLAIN, 정렬별 p95
4. 가짜 할인 탐지: price_snapshot 기반
