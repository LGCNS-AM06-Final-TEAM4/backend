# WBS 2.4.6 홈 인기순·보기 전환·내 취향 해금·탐색 종료 응답

[공유 WBS 69행](https://docs.google.com/spreadsheets/d/1QUaSXXpdjc8veppYj1H6SUFwyQuC_sKAjVPCjSWDol4/edit#gid=1070010060&range=B69:E69)과 [공유 API 취향서비스](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102) 기준이다. 과거 1-C 문서의 노출 성공 204 예시는 현행 PREF-026의 200과 data=null로 대체한다.

## API와 저장 기준

모든 경로는 /api/v1/home 하위이며 Gateway가 검증한 회원 ID를 사용한다.

| API | 경로 | 처리 |
|---|---|---|
| PREF-010 | GET /categories | 전체를 먼저 두고 적용 중인 상품 사본의 카테고리를 읽는다. |
| PREF-011 | PUT /sessions/current/scope | 세션 생성, 재개, 범위 변경, 보기 전환, 인계, 활성 안전 접수 복구 |
| PREF-013 | GET /products | 같은 판의 인기순 목록을 기준 상품 포함, 후속 커서 또는 명시적 재시작으로 조회한다. |
| PREF-014 | GET /unlock-status | 확정 LIKE 진행도와 최초 모달 대기 상태만 읽는다. |
| PREF-015 | PUT /unlock-status/modal-seen | FIRST_UNLOCK_MODAL의 SHOWN과 같은 명령으로 처리한다. |
| PREF-019 | GET /daily-summary | 유효한 내 취향 소진 기록을 확인하고 KST 오늘의 고유 노출 상품 수를 센다. |
| PREF-026 | POST /impressions | 현재 카드 최초 표시를 기록하고 전체 내 취향에서만 순번과 최근 9개 상품 이력을 갱신한다. |
| PREF-028 | PUT /guides/{guideCode} | 표시와 종료를 별도로 저장하고 안내별 종료 동작을 제한한다. |

2.4.5의 사용자 잠금, 명령 영수증, 안전 검사와 노출 근거를 공유한다. 같은 세션에서 모드 또는 카테고리가 바뀌고 카드 공급에 성공해야 Pending을 확정한다. 활성 STAGED_SAFETY가 있으면 기존 세션으로 재개해 safetyActionId를 복구하고 PREF-027을 완료한다. 제외된 카드는 다시 표시하지 않는다.

V2 스키마와 E09 복합 PK·제약을 유지한다. navigation_state에 표시 주체, 슬롯 위치, 개인화 순번·최근 상품, 안내 토큰, 소진 판을 보관한다. 최초 해금 시 모달과 탭 안내 자격을 함께 만든다. 현행 회원 UUID를 source_lifecycle_key로 사용한다. 계정 재가입 시 ID 재사용 여부와 별도 수명 키 공급은 Identity 연동에서 확인한다. 미표시 여부가 불명확한 기존 예약은 인계 시 자동 재발급하지 않는다. 초기화 억제와 탈퇴 정리는 2.4.9에서 연결한다.

## 연동 경계

- HomeSupply는 검증 완료된 순서와 동일 판의 표시 정보를 제공하는 인터페이스다. 운영 구현이 없으면 신규 카드와 목록은 503 CARDS_NOT_READY다. 임시 추천이나 테스트 데이터로 대체하지 않는다. 기존 유효 세션은 저장된 슬롯으로 재개할 수 있다.
- 2.4.11에서 판과 적격 후보를 연결한다. 카테고리 ID는 recommendationV2.categoryId 또는 사본의 categoryId, 이름은 categoryPath 첫 항목 또는 category_leaf를 읽는다. 동일 ID의 이름이 충돌하면 제외한다. 실적재 시 표시명과 팀 정렬 기준을 확인한다. 승인 사전과 안전 메타데이터 설정은 2.4.5와 같다.
- 2.4.12에서 개인화 점수와 탐색·대체 평가 결과를 연결한다. 2.4.13에서 첫 묶음과 목록을 공급하고 PREF-012로 이어간다. 공급 구현은 사용자·세대·판·범위에 귀속된 커서를 검증하고 불일치 시 CURSOR_INVALID를 반환한다. 공급 지연은 빈 Optional로, 실제 소진은 exhausted=true인 빈 묶음으로 구분한다. 사용자 잠금 안에서는 준비된 결과만 읽는다.
- 공급자가 전달하는 noImageApproved는 승인된 무이미지 표시일 때만 참이다. 표시 정보 누락은 소진으로 처리하지 않는다. 프로세스 메모리 색인과 DB 일괄 적용은 현행 WBS 기준이다. Redis 임시 저장은 이 작업에서 도입하지 않았다.
- HomeCartCounts는 사용자와 KST 자정 Instant를 받는 ORD-I01 연결 지점이다. 신규 OpenFeign 호출은 협업규칙에 따른 인프라 사전 협의 후 연결한다. 미연결·조회 실패 시 두 수는 null이다. 추가 수는 현재 남은 신규 장바구니 묶음 기준의 근사값이다.
- 2.4.15에서 실제 공급·장애·동시성, Gateway와 클라이언트 표시 권한 인계를 통합 검증한다. 현재 API는 기기 식별자를 별도로 받지 않으므로 서버 발급 토큰과 명시적 takeover를 사용한다.

## 검증

Java 17과 Docker에서 `./gradlew :preference-service:test --tests '*SwipePostgresTest'` 및 `./gradlew build`를 실행한다. PostgreSQL 18과 MockMvc를 사용하며 추천 공급과 장바구니 응답은 테스트 대역이다. 실제 서비스 간 통신과 운영 성능은 이 테스트의 검증 범위에 포함되지 않는다.
