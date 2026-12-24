# WBS 2.3.4 상품 검색·자동완성·후보 조회

[PR #120 리뷰](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/120#issuecomment-7973194141) 반영 범위는 검색·상세·온보딩 회원 인증, 서비스 간 키 검증, 안전 검수 자료의 준비 여부, 취향 호출의 트랜잭션 경계 및 조합 후보 일괄 조회다.

## 구현 계약

공용 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103)의 `catalog-service` CAT-003·004·I02와 PREF-I03을 따른다.

| API | 동작 |
|---|---|
| GET `/api/v1/products/search` | 상품명·브랜드 포함 검색, NFKC/공백/소문자 정규화, 알레르기 필터 후 totalCount, POPULAR·PRICE_ASC·PRICE_DESC, 기본 20건·최대 100건 |
| GET `/api/v1/products/search/autocomplete` | 1자부터 검색어·상품 후보, 중복 검색어 제거, 초기 각 5개 배정 후 부족한 쪽을 보충해 총 10개 이하, 최근 검색어 미기록. 상품 후보의 `imageUrl`은 검색과 같은 대표 이미지 URL이며 없으면 null |
| GET `/internal/v1/products/candidates` | 내부 `X-Internal-Key` 검증. 상품명·브랜드·재료·분류 조건을 교차 적용. 재료는 활성 사전/별칭과 product_ingredient로만 찾음 |

자동완성의 5+5 배분과 size 최대 100은 기존 문서의 제안/구현 제한으로 선택했다. 공용 명세의 파라미터·성공 응답 중 자동완성 상품 후보에 `imageUrl`만 추가했다(화면 P-02a에 상품 사진이 있음). 0건 안내 문구와 화면 이동은 프런트엔드가 totalCount/items로 처리한다.

일반 검색은 알레르기만 제외하며 못 먹는 재료나 추천 자격을 검색 제외에 사용하지 않는다. `%`·`_`도 리터럴로 비교한다. 인기 점수와 판매가 NULL/미확인은 항상 뒤로 보내고 동점은 원형 ID의 Unicode 코드 포인트 순서로 정렬한다. 삭제 상품은 제외한다. 가격·품절·평점·리뷰 수의 미확인은 null을 유지한다.

후보 조회에서는 판매 상태 또는 정수 판매가가 미확인인 상품을 제외한다. `excludeSoldOut=false`의 품절 후보는 표시용이며 선택 가능하다는 뜻이 아니다. 사용자 알레르기 판단·경고·대체 결정은 Combination 계약에 남긴다. imageVersion은 근거가 없어 null이다. 재료 사전 또는 검수 연결의 공급 범위를 선언하지 못하면 재료 조건 요청은 `503 INGREDIENT_DATA_NOT_READY`다.

## 실행·페이지·이력

기존 `search_query_execution`, `recent_search_state`, `recent_search`, `command_receipt`를 재사용한다. 스키마 변경과 새 마이그레이션은 없다. 검색·알레르기 테이블은 PostgreSQL의 같은 읽기 스냅샷에서 확인한다.

- 재가입 시 새 ID를 발급하고 기존 ID를 재사용하지 않는 정책에 따라 `lifecycle_key = user_id`로 처리한다. 검색·자동완성은 Gateway가 검증한 회원 ID로 최초 상태를 생성하고 기존 탈퇴 표식과 수명 불일치를 차단한다. DB 트랜잭션 밖에서 PREF-I03을 호출한 뒤 REPEATABLE READ 트랜잭션에서 계정 행을 잠그고 탈퇴 여부와 수명을 다시 확인한다.
- 같은 사용자·수명·출처·Search-Request-Id는 같은 실행을 사용한다. 조건이 바뀌면 422다. 요청 ID가 없는 자동완성은 실행 행을 저장하지 않는다. 신규 UUIDv7은 서버 시각 ±5분 안에서만 등록하며, 기존 재시도에 이 등록 시간 검사를 다시 적용하지 않는다.
- UUIDv7에만 queryId·서명된 selectionToken을 제공한다. 헤더 없음/UUIDv4에는 선택 집계용 ID·토큰을 노출하지 않는다. 토큰은 해당 페이지 상품 ID와 사용자·수명·출처·실행을 묶고 최초 발급 시각부터 30분이며 재발급으로 연장하지 않는다. DB 실행 만료는 24시간이다. CAT-008 수락·집계와 만료 행 정리는 2.3.9 연동 범위다.
- 서명 커서는 사용자·수명·조건·실행·페이지 크기·다음 위치·상품 결과 및 안전 판 지문을 묶는다. 결과가 그대로인 동안만 위치 기반 다음 페이지를 허용한다. 조건·상품 결과·안전 판 변경은 409, 유효 시간 만료는 410이다.
- 최근 검색 기록은 첫 페이지에서 Search-Request-Id와 Recent-Search-Version이 함께 있을 때만 이력 판을 대조해 원자 저장한다. 동일 요청 재확인은 새 이력 쓰기를 하지 않는다. 먼저 기록하지 않았던 실행에 뒤늦게 태그를 붙여도 쓰지 않는다. 정렬 변경·다음 페이지 요청에서는 클라이언트가 기록 헤더를 보내지 않아야 한다.
- 최근 검색은 활성 최신 10개만 보존하고 동일 정규화 키를 갱신한다. `SearchTokens.historyTag`는 사용자·수명·이력 revision을 묶는 강한 ETag 발급기로, 후속 CAT-005가 반드시 같은 발급기를 사용해야 한다. CAT-005·006 공개 엔드포인트는 2.3.5 범위다.
- 동시 요청의 직렬화/트랜잭션 재시도 충돌은 503으로 실패하며, 동일 원요청으로 재확인한다. 결과를 임의로 0건으로 바꾸거나 요청 ID를 자동 교체하지 않는다.

selectionToken 소비자는 `SearchTokens.selection`의 서명·만료 검증 후 현재 사용자·수명·허용 출처·DB 실행·상품 소속을 확인해야 한다. 실제 선택 기록은 이번 작업에서 만들지 않는다.

## 검색 조회 방식 (QueryDSL)

상품 검색(CAT-003)은 `ProductSearchQueryRepository`가 QueryDSL로 검색어 조건과 정렬을 DB에서 처리하고, 조건에 맞는 상품만 읽는다. 알레르기 판정, totalCount, 커서 지문과 페이지 자르기는 전처럼 `ProductSearchService`가 한다. 상품 검색의 요청·응답은 바뀌지 않는다.

자동완성(CAT-004)과 후보 조회(CAT-I02)는 전처럼 `SearchRepository.products()`로 읽어 Java에서 거른다. 두 방식의 규칙이 같아야 하므로 `SearchText`, `ProductPrice.won`, `ProductSearchService.comparator`를 바꾸면 `ProductSearchQueryRepository`도 함께 바꾼다. `ProductSearchQueryRepositoryPostgresTest`가 두 결과를 비교한다.

- QueryDSL은 OpenFeign이 관리하는 `io.github.openfeign.querydsl` 7.8을 쓴다.
- 소문자 변환에 `pg_unicode_fast`를 써서 PostgreSQL 18 이상이 필요하다.
- 상품명 일부를 찾는 조건이라 일반 인덱스를 쓰지 못하고 상품 전체를 훑는다.

## 안전 공급과 배포 설정

PREF-I03은 아직 공급 구현과 인증 연동 검증이 필요하다. 이 작업은 취향 DB를 직접 읽거나 사용자 원문을 복사하지 않는다. `PreferenceSearchSafetyClient`는 설정된 내부 URL에 `X-Internal-Key`를 전송하고 2초 연결·3초 응답 제한, 리다이렉트 미추적을 적용한다. 현재는 요청마다 재조회하여 별도 EVT-003 캐시 무효화 없이 오래된 제약을 재사용하지 않는다. 새 내부 동기 호출의 인프라 협의·권한 확인 전 배포 활성화하지 않는다.

| 환경변수 | 의미 |
|---|---|
| SEARCH_TOKEN_KEY | 전용 무작위 키 32바이트 이상을 표준 Base64로 인코딩. 서비스 인스턴스 간 동일하게 공급. 로그인 서명 키와 분리 |
| SEARCH_PREFERENCE_URL | 확인된 취향서비스 기본 URL. 운영은 인증된 내부 TLS 경로 사용 |
| INTERNAL_API_KEY | 업무 서비스가 공유하는 내부 호출 키. 미설정, 누락, 중복 또는 불일치 시 내부 요청은 401. 취향 조회 실패 시 회원 검색은 503 |
| SEARCH_DICTIONARY_VERSION / SEARCH_ALLERGEN_CODES | 승인한 알레르기 사전 판과 정규 코드 목록. DB dictionary_release의 PUBLISHED 판과 일치해야 함 |
| SEARCH_INGREDIENT_DICTIONARY_VERSION / SEARCH_INGREDIENT_DATA_READY | 검수된 재료 사전 판과 연결 공급 범위 확인. 기본 false |

알레르기를 가진 사용자에게는 `product_allergen`에 알레르기 정보가 하나 이상 있고, 그 정보가 모두 `VERIFIED`이며 코드와 관계(`CONTAINS`·`MAY_CONTAIN`)를 확인할 수 있는 상품만 보여 준다. 알레르기 정보가 없는 상품은 알레르기가 없다고 추정하지 않고 제외한다. 상품별 승인 목록 설정(`catalog.search.safety-approvals`)은 없앴다. 그래서 적재 작업은 상품 내용이 바뀌면 알레르기 정보와 검수 상태도 같은 트랜잭션에서 갱신하고, 원천의 `CONTAINED`를 `CONTAINS`로 바꿔 넣어야 한다. PREF-I03의 명시적 NONE은 정상 빈 코드 배열로 공급되므로 이런 상품 단위 알레르기 검수를 안전 확인으로 꾸며내지 않고도 일반 검색을 제공할 수 있다. 사용자 미응답·미매핑·알 수 없는 코드·사전 불일치·공급 실패는 503이다.

Gateway가 외부의 `X-User-Id`를 제거하고 JWT 검증 후 사용자 ID를 넣는다. Catalog의 상세·검색·자동완성과 Preference의 온보딩은 이 헤더를 읽는다. 회원 헤더가 중복되거나 서버 Principal과 다르면 401로 거절한다. 서비스 포트는 외부에서 직접 접근할 수 없도록 유지한다.

조합용 후보 조회와 온보딩 완료 조회는 회원 인증과 별개로 내부 키를 확인한다. 공유 키는 호출 서비스별 역할을 구별하지 못한다. 로컬 Compose의 키 전달은 [PR #122](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/122)에서 관리한다. PREF-I03의 실제 공급과 계정·검수 자료 적재는 별도 연동 항목이다.

알레르기가 등록된 사용자는 위 조건을 만족하는 상품이 하나도 없으면 검색과 자동완성 모두 `503 SAFETY_CONTEXT_NOT_READY`를 받는다. 이때 실행·이력·토큰을 만들지 않는다. 검수된 상품이 모두 필터링되면 정상 0건을 반환한다. 알레르기 없음이 확인된 사용자는 검수된 상품이 없어도 검색할 수 있다.

## [최초 검색 상태 생성](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/120#pullrequestreview-6471068384)

[추가 리뷰](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/120#pullrequestreview-6471892720)에 따라 미구현 Identity 계정 수명 API 호출과 설정을 제거했다. 회원 인증 누락은 401, 로컬 탈퇴 표식은 403, 수명 불일치는 503 SEARCH_HISTORY_NOT_READY로 처리한다.

- 최초 요청은 짧은 READ COMMITTED 트랜잭션에서 사용자 PK 충돌 시 삽입을 생략한 뒤 행을 잠그고 재검증한다. 기존 행의 수명·revision·탈퇴 표식을 덮어쓰지 않는다. 이후 취향 조회가 실패하더라도 초기 상태 행은 남을 수 있으며, 검색 실행과 최근 검색어는 기록하지 않는다.
- 탈퇴 처리 측은 상태 행이 없는 사용자에게도 같은 PK로 차단 표식을 저장해야 한다. Catalog의 EVT-001 수신은 아직 구현되지 않았다.

### 탈퇴 차단 연동 현황

[develop 36b3463](https://github.com/LGCNS-AM06-Final-TEAM4/backend/tree/36b3463) 코드 검토 기준이다.

- Identity는 WITHDRAWN 계정의 로그인과 갱신을 거부한다. 탈퇴 API와 EVT-001 발행 코드는 확인되지 않았다.
- Gateway는 JWT 서명, 시간 및 사용자 식별자를 검증한다. 기존 토큰의 탈퇴 여부는 조회하지 않으므로 Catalog의 차단 표식이 없으면 만료 전까지 요청이 통과할 수 있다. 탈퇴 즉시 차단은 보장되지 않는다.
- Order는 Redis Streams의 identity-events에서 UserWithdrawn을 받아 withdrawal_state로 먼저 차단하고 처리 결과를 EVT-007 Outbox에 저장한다. 이 상태는 Catalog에 공유되지 않는다.
- 실제 검색에는 PREF-I03 공급 및 검색 환경변수 설정이 필요하다. 미연동 시 안전 정보 조회가 503으로 실패할 수 있다.

## 조회 테이블 7열 비교

| product_read_model 열 | 원본과의 대응·이번 결정 |
|---|---|
| product_id | 원형 product.product_id 재사용 |
| name | 원본 상품명 사용. 사본 값이 달라도 검색·표시에 사용하지 않음 |
| brand | 원본 브랜드 사용 |
| unit | 원본 unit에 대응하나 CAT-003 카드 응답 필드는 아님 |
| image_url | 원본 저장 대표 URL 또는 null 사용 |
| source_revision | 원본 수정판과 일치만으로 독립 이미지 판 검증을 대신할 수 없음 |
| image_version | 원본 상품 이미지 묶음 판의 발급 근거가 없어 검증 불가 |

따라서 조회 테이블로 전환하지 않는다. 통합 테스트는 사본에 잘못된 상품명/대표 이미지를 넣고도 원본 응답이 유지되는지 검증한다.

## 최초 구현 검증 기록

검증은 PostgreSQL 18 Testcontainers의 격리 DB와 MockMvc HTTP 경로로 수행한다. 실제 브라우저 E2E, 실제 취향 공급, 실제 Gateway·Combination 호출, 운영 데이터 적재는 이번 자동 테스트의 검증 범위가 아니다.

| 변경 전 | 변경 후 | 근거·제한 |
|---|---|---|
| Catalog는 상세 조회만 구현 | 검색·자동완성·내부 후보 조회 추가 | MockMvc와 실제 PostgreSQL 18 트랜잭션 검증 |
| 검색 안전 판정·실행·페이지 처리 없음 | 안전 공급 검증, 페이지별 선택 토큰, 판 변경 시 커서 거부 | 취향 공급은 테스트 대역이며 실제 연동 대기 |
| 이력 조건·중복 요청 처리 없음 | 최초 조건부 기록, 동일 실행 미재기록, 최신 10개·롤백 검증 | CAT-005·006 엔드포인트는 후속 WBS |
| 조회 사본 전환 근거 미확인 | 원본 유지, 잘못된 사본이 검색 응답에 영향을 주지 않음 | 성능 개선율 NOT_MEASURED |

Catalog 테스트 66건 통과, 실패·생략 0건. 기존 33건에 33건을 추가했다. 새 테스트는 PostgreSQL 검색 통합 24건, 정규화·ID 정렬 3건, 토큰·ETag 3건, 내부 공급자 HTTP 계약 3건이다. 실제 commit/rollback이 수행되도록 검색 테스트는 테스트 메서드 전체를 감싸는 트랜잭션을 사용하지 않고 전용 컨테이너 DB를 각 테스트 전에 초기화한다. 같은 원요청 두 건의 동시 실행에서도 이력·receipt·revision이 한 번만 반영되고 동일 요청으로 재확인되는 것을 검증했다.

Java 17에서 `./gradlew.bat build --console=plain` 성공(4분 13초, 70개 작업 중 53개 실행·17개 최신 상태). 이 빌드는 Catalog 65건을 포함한 408건 보고서가 모두 실패·오류·생략 0건이었다. 이후 동시 요청 테스트 1건만 추가하고 `./gradlew.bat :catalog-service:test --console=plain`를 다시 실행해 Catalog 66건 통과를 확인했다(42초). 최종 Java 테스트 보고서 합계는 409건이다. Python 코드는 변경하지 않았으며 이 Gradle 결과를 Python 검증으로 표현하지 않는다.

## PR #120 리뷰 반영 검증 · 2026-12-23

Java 17에서 `./gradlew.bat build --continue --console=plain`이 3분 44초 만에 성공했다. 9개 모듈의 Java 테스트 416건이 통과했다. Catalog 73건, Preference 38건을 포함하며 실패·오류·생략은 모두 0건이다.

| 검증 대상 | 확인한 결과 |
|---|---|
| 회원 및 내부 인증 | MockMvc로 Gateway 회원 헤더와 내부 키를 검증하고, 취향 호출의 내부 키 전송은 HTTP 테스트 대역으로 확인했다. |
| 상품 검수 | 검수 근거 누락과 판 불일치 시 503을 반환한다. 검수 후 모두 제외된 경우는 200과 빈 결과를 반환한다. |
| 취향 응답 대기 | 취향 조회 시 DB 트랜잭션이 없으며, 대기 중 탈퇴하거나 계정 수명이 바뀐 사용자의 이전 응답을 사용하지 않는다. |
| [후보 반복 조회](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/120#discussion_r5014177355) | PostgreSQL 18 테스트 컨테이너에서 후보 100개를 반환할 때 `pg_stat_statements`로 이미지·재료·속성 조회가 각각 1회 실행됨을 확인했다. |

후보 부가 정보 조회 횟수만 측정했다. 운영 응답 시간과 실제 Gateway → Catalog → PREF-I03 연동은 검증하지 않았다.

### 이전 구현 검증 · Identity 호출 제거 전 최초 검색 상태 생성 · 2026-12-23

Java 17 전체 Gradle 빌드가 49초에 성공했다. 70개 작업 중 7개를 실행하고 63개는 최신 상태였다. Catalog 79건(검색 PostgreSQL 34건과 Identity HTTP 대역 2건 포함), 전체 Java 보고서 422건에서 실패·오류·생략은 0건이다. 첫 자동완성 10건을 동시에 요청해 10건 모두 성공하고 상태 행이 하나만 추가됨을 확인했다. 기존 revision 보존, 탈퇴 표식 우선 처리, 재가입 ID 분리, 미확인 계정과 수명 불일치 차단을 검증했다. 실제 Identity와 PREF-I03 연동은 대기 중이다.

### WBS 2.3.4 · Identity 동기 조회 제거 · 2026-12-23

2.3.4 브랜치에서 Java 17 Gradle 전체 빌드가 성공했다. Catalog 78건, 전체 Java 보고서 421건에서 실패·오류·생략은 모두 0건이다. 70개 작업 중 7개를 실행하고 63개는 최신 상태였다. PostgreSQL 테스트에서 최초 자동완성 동시 10건, 인증 누락, 탈퇴 표식과 최초 생성 충돌, 검색 및 자동완성 403, 취향 조회 중 탈퇴와 수명 변경을 검증했다. 테스트에서 탈퇴 표식을 직접 저장했다. 실제 이벤트 송수신 및 최신 develop 병합 빌드는 검증하지 않았다.
