# WBS 2.3.4 상품 검색·자동완성·후보 조회

2026-12-22. 사용자 요청 “#94 병합됐어. 2.3.4 진행하자”에 따라 이 작업의 구현을 시작했다. 이 명시적 후속 요청을 2.3.4의 착수 승인으로 적용하며, 이전의 전체 개발 보류를 다른 WBS나 공유 ERD/API 변경까지 해제한 것으로 보지 않는다. `backend`의 최신 develop `c96b8b8`에서 `feat/2.3.4-catalog-search`를 생성했다. 기존 PoC와 `요리조리-backend`는 변경하지 않는다.

## 구현 계약

공용 [API 명세서](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103)의 `catalog-service` CAT-003·004·I02와 PREF-I03을 따른다. 같은 대화에서 읽은 온라인 계약과 승인된 2-A/1-A/C-2 문서를 대조했다. 구현 시작 시 읽기 할당량 초과로 재조회에 실패했으나, 이후 `catalog-service!G8:P9`, `A15:P15`, `preference-service!A39:P39` 재조회에 성공했다. 공급자 파일 수정 시각은 `2026-12-22T07:43:38.335Z`이며 대조한 계약은 동일했다.

| API | 동작 |
|---|---|
| GET `/api/v1/products/search` | 상품명·브랜드 포함 검색, NFKC/공백/소문자 정규화, 알레르기 필터 후 totalCount, POPULAR·PRICE_ASC·PRICE_DESC, 기본 20건·최대 100건 |
| GET `/api/v1/products/search/autocomplete` | 1자부터 검색어·상품 후보, 중복 검색어 제거, 초기 각 5개 배정 후 부족한 쪽을 보충해 총 10개 이하, 최근 검색어 미기록 |
| GET `/internal/v1/products/candidates` | 내부 `COMBINATION_SERVICE` 역할 요구. 상품명·브랜드·재료·분류 조건을 교차 적용. 재료는 활성 사전/별칭과 product_ingredient로만 찾음 |

자동완성의 5+5 배분과 size 최대 100은 기존 문서의 제안/구현 제한으로 선택했다. 공용 명세의 파라미터·성공 응답을 변경하지 않는다. 0건 안내 문구와 화면 이동은 프런트엔드가 totalCount/items로 처리한다.

일반 검색은 알레르기만 제외하며 못 먹는 재료나 추천 자격을 검색 제외에 사용하지 않는다. `%`·`_`도 리터럴로 비교한다. 인기 점수와 판매가 NULL/미확인은 항상 뒤로 보내고 동점은 원형 ID의 Unicode 코드 포인트 순서로 정렬한다. 삭제 상품은 제외한다. 가격·품절·평점·리뷰 수의 미확인은 null을 유지한다.

후보 조회에서는 판매 상태 또는 정수 판매가가 미확인인 상품을 제외한다. `excludeSoldOut=false`의 품절 후보는 표시용이며 선택 가능하다는 뜻이 아니다. 사용자 알레르기 판단·경고·대체 결정은 Combination 계약에 남긴다. imageVersion은 근거가 없어 null이다. 재료 사전 또는 검수 연결의 공급 범위를 선언하지 못하면 재료 조건 요청은 `503 INGREDIENT_DATA_NOT_READY`다.

## 실행·페이지·이력

기존 `search_query_execution`, `recent_search_state`, `recent_search`, `command_receipt`를 재사용한다. 스키마 변경과 새 마이그레이션은 없다. 검색·알레르기 테이블은 PostgreSQL의 같은 읽기 스냅샷에서 확인한다.

- 요청마다 계정 상태 행을 잠그고 현재 안전 정보를 다시 읽는다. 수명 미확인은 503, 탈퇴 표식은 403이며 요청으로 계정 상태를 생성하지 않는다. Identity에서 검증한 수명 공급은 별도 연동 사항이다.
- 같은 사용자·수명·출처·Search-Request-Id는 같은 실행을 사용한다. 조건이 바뀌면 422다. 신규 UUIDv7은 서버 시각 ±5분 안에서만 등록하며, 기존 재시도에 이 등록 시간 검사를 다시 적용하지 않는다.
- UUIDv7에만 queryId·서명된 selectionToken을 제공한다. 헤더 없음/UUIDv4에는 선택 집계용 ID·토큰을 노출하지 않는다. 토큰은 해당 페이지 상품 ID와 사용자·수명·출처·실행을 묶고 최초 발급 시각부터 30분이며 재발급으로 연장하지 않는다. DB 실행 만료는 24시간이다. CAT-008 수락·집계와 만료 행 정리는 2.3.9 연동 범위다.
- 서명 커서는 사용자·수명·조건·실행·페이지 크기·다음 위치·상품 결과 및 안전 판 지문을 묶는다. 결과가 그대로인 동안만 위치 기반 다음 페이지를 허용한다. 조건·상품 결과·안전 판 변경은 409, 유효 시간 만료는 410이다.
- 최근 검색 기록은 첫 페이지에서 Search-Request-Id와 Recent-Search-Version이 함께 있을 때만 이력 판을 대조해 원자 저장한다. 동일 요청 재확인은 새 이력 쓰기를 하지 않는다. 먼저 기록하지 않았던 실행에 뒤늦게 태그를 붙여도 쓰지 않는다. 정렬 변경·다음 페이지 요청에서는 클라이언트가 기록 헤더를 보내지 않아야 한다.
- 최근 검색은 활성 최신 10개만 보존하고 동일 정규화 키를 갱신한다. `SearchTokens.historyTag`는 사용자·수명·이력 revision을 묶는 강한 ETag 발급기로, 후속 CAT-005가 반드시 같은 발급기를 사용해야 한다. CAT-005·006 공개 엔드포인트는 2.3.5 범위다.
- 동시 요청의 직렬화/트랜잭션 재시도 충돌은 503으로 실패하며, 동일 원요청으로 재확인한다. 결과를 임의로 0건으로 바꾸거나 요청 ID를 자동 교체하지 않는다.

selectionToken 소비자는 `SearchTokens.selection`의 서명·만료 검증 후 현재 사용자·수명·허용 출처·DB 실행·상품 소속을 확인해야 한다. 실제 선택 기록은 이번 작업에서 만들지 않는다.

## 안전 공급과 배포 설정

PREF-I03은 아직 공급 구현과 인증 연동 검증이 필요하다. 이 작업은 취향 DB를 직접 읽거나 사용자 원문을 복사하지 않는다. `PreferenceSearchSafetyClient`는 설정된 내부 URL/Authorization만 사용하고 2초 연결·3초 응답 제한, 리다이렉트 미추적을 적용한다. 현재는 요청마다 재조회하여 별도 EVT-003 캐시 무효화 없이 오래된 제약을 재사용하지 않는다. 새 내부 동기 호출의 인프라 협의·권한 확인 전 배포 활성화하지 않는다.

| 환경변수 | 의미 |
|---|---|
| SEARCH_TOKEN_KEY | 전용 무작위 키 32바이트 이상을 표준 Base64로 인코딩. 서비스 인스턴스 간 동일하게 공급. 로그인 서명 키와 분리 |
| SEARCH_PREFERENCE_URL | 확인된 취향서비스 기본 URL. 운영은 인증된 내부 TLS 경로 사용 |
| SEARCH_PREFERENCE_AUTHORIZATION | 실제 공급자가 검증하는 내부 Authorization 값. 형식을 확인하지 않고 임의 생성하지 않음 |
| SEARCH_DICTIONARY_VERSION / SEARCH_ALLERGEN_CODES | 승인한 알레르기 사전 판과 정규 코드 목록. DB dictionary_release의 PUBLISHED 판과 일치해야 함 |
| SEARCH_INGREDIENT_DICTIONARY_VERSION / SEARCH_INGREDIENT_DATA_READY | 검수된 재료 사전 판과 연결 공급 범위 확인. 기본 false |

알레르기를 가진 사용자에게 노출할 상품은 `catalog.search.safety-approvals` 설정으로 상품 ID·catalogVersion·sourceRevision·dictionaryVersion을 함께 제공해야 한다. 이 설정은 공개 상품 목록이 아니라 **빈 알레르기 목록까지 검수됐다는 근거**다. 해당 판과 일치하고 product_allergen의 코드·관계·VERIFIED 상태가 확인된 상품만 통과한다. 근거 없는 상품은 제외한다. PREF-I03의 명시적 NONE은 정상 빈 코드 배열로 공급되므로 이런 상품 단위 알레르기 검수를 안전 확인으로 꾸며내지 않고도 일반 검색을 제공할 수 있다. 사용자 미응답·미매핑·알 수 없는 코드·사전 불일치·공급 실패는 503이다.

Catalog의 실제 회원 Principal 연결과 내부 역할 매핑은 배포 환경의 인증 필터에서 제공해야 한다. 외부 X-User-Id만으로 회원/내부 역할을 인정하지 않는다. 이 경계가 아직 연결되지 않은 환경에서는 401/403이며, 기능 테스트의 Principal·내부 역할 주입을 실제 Gateway 실연동으로 표현하지 않는다. DB 계정 상태·사전·검수 데이터의 실제 공급도 별도 확인한다.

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

따라서 조회 테이블로 전환하지 않는다. 통합 테스트는 사본에 잘못된 상품명/대표 이미지를 넣고도 원본 응답이 유지되는지 검증한다. 조회 성능 개선과 실제 14,431건 부하 수치는 아직 측정하지 않았으며 개선율을 주장하지 않는다.

## 검증 기록

검증은 PostgreSQL 18 Testcontainers의 격리 DB와 MockMvc HTTP 경로로 수행한다. 실제 브라우저 E2E, 실제 취향 공급, 실제 Gateway·Combination 호출, 운영 데이터 적재는 이번 자동 테스트의 검증 범위가 아니다.

| 변경 전 | 변경 후 | 근거·제한 |
|---|---|---|
| Catalog는 상세 조회만 구현 | 검색·자동완성·내부 후보 조회 추가 | MockMvc와 실제 PostgreSQL 18 트랜잭션 검증 |
| 검색 안전 판정·실행·페이지 처리 없음 | 안전 공급 검증, 페이지별 선택 토큰, 판 변경 시 커서 거부 | 취향 공급은 테스트 대역이며 실제 연동 대기 |
| 이력 조건·중복 요청 처리 없음 | 최초 조건부 기록, 동일 실행 미재기록, 최신 10개·롤백 검증 | CAT-005·006 엔드포인트는 후속 WBS |
| 조회 사본 전환 근거 미확인 | 원본 유지, 잘못된 사본이 검색 응답에 영향을 주지 않음 | 성능 개선율 NOT_MEASURED |

Catalog 테스트 66건 통과, 실패·생략 0건. 기존 33건에 33건을 추가했다. 새 테스트는 PostgreSQL 검색 통합 24건, 정규화·ID 정렬 3건, 토큰·ETag 3건, 내부 공급자 HTTP 계약 3건이다. 실제 commit/rollback이 수행되도록 검색 테스트는 테스트 메서드 전체를 감싸는 트랜잭션을 사용하지 않고 전용 컨테이너 DB를 각 테스트 전에 초기화한다. 같은 원요청 두 건의 동시 실행에서도 이력·receipt·revision이 한 번만 반영되고 동일 요청으로 재확인되는 것을 검증했다.

Java 17에서 `./gradlew.bat build --console=plain` 성공(4분 13초, 70개 작업 중 53개 실행·17개 최신 상태). 이 빌드는 Catalog 65건을 포함한 408건 보고서가 모두 실패·오류·생략 0건이었다. 이후 동시 요청 테스트 1건만 추가하고 `./gradlew.bat :catalog-service:test --console=plain`를 다시 실행해 Catalog 66건 통과를 확인했다(42초). 최종 Java 테스트 보고서 합계는 409건이다. Python 코드는 변경하지 않았으며 이 Gradle 결과를 Python 검증으로 표현하지 않는다.
