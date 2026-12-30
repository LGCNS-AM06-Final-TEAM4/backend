# WBS 2.4.11 · 취향서비스의 Catalog 추천판 수신

기준은 develop `d04bb0b`과 [CAT-I05 발행기](WBS_2.3.10_추천용발행판.md)다. 상품서비스 회신 전까지 검증 가능한 범위를 구현했다. 운영 활성화 및 재료 사전 전환 완료는 보류한다.

## 실행 조건

기본값은 동기화 비활성이다. 검증된 파일과 설정을 배포하기 전에는 임의 사전이나 샘플 값으로 발행판을 승인하지 않는다. 사용자 계정·상품 원본 DB를 직접 읽지 않는다.

| Spring 설정 | 의미 |
|---|---|
| `preference.snapshot.enabled` | true일 때 주기 수신과 인기순 HomeSupply를 등록한다. |
| `preference.snapshot.initial-delay-ms`, `preference.snapshot.interval-ms` | 첫 실행 지연과 작업 종료 후 다음 실행까지의 간격. 기본 0과 60000ms다. |
| `preference.home.approved-dictionary` | manifest.dictionaryVersion과 일치할 승인 속성 사전판 |
| `preference.snapshot.dictionary-file` | 프로세스에서 읽을 수 있는 승인 JSON 파일 경로. 배열 안에 id, scope, kind, value, match_eligible이 필요하다. |
| `preference.snapshot.dictionary-sha256` | 승인 원본 바이트의 SHA-256 소문자 HEX. 설정값·로컬 파일·manifest 3개를 대조한다. |
| `preference.home.approved-safety-metadata` | 상품별 safetyMetadataVersion과 대조하는 승인 알레르기 사전판 |
| `clients.catalog.url`, `INTERNAL_API_KEY` | 기존 Catalog 호출 주소 또는 서비스 디스커버리와 내부 공유 키를 사용한다. |

## 수신과 장애 처리

1. I05 최초 조회에 size=500을 보내고 이후에는 cursor만 보낸다. 로컬 색인과 DB의 판·해시·사전이 일치할 때만 knownVersion과 knownManifestHash를 사용한다. 재시작 시 전체를 다시 받는다.
2. 전체 items를 받은 순서대로 RFC 8785로 직렬화해 검증한다. 상품 ID의 선행 0과 null 필드를 유지한다. 페이지 혼합·중복·순서·수량 오류, 사전 불일치, 검수되지 않은 COMPLETE 응답은 적용하지 않는다.
3. I03 전체 순회로 이번 판에 필요한 일반행을 보충한다. I05의 productVersion과 I03의 sourceRevision을 대조하고, 전환 직전에 I05의 UNCHANGED를 확인한다. I03 독립 증분 동기화와 EVT-006 구독은 이 작업에 포함하지 않는다.
4. PostgreSQL 트랜잭션 안에서 기존 적용판, 활성 제약, 사전 정의와 상품별 수정 버전을 검사한다. 일반행은 일반 catalog_version을 유지하고 source_payload.recommendationV2.catalogVersion이 추천판을 가리킨다. 다른 하위 객체를 보존하고 신규 판에 없는 추천 정보만 제거한다. 동시 적용 충돌과 쓰기 실패는 롤백한다.
5. 새 판을 받는 동안과 통신·검증·저장 실패 시 DB 적용판과 일치하는 기존 메모리 색인을 유지한다. 새 판은 저장 커밋 후 교체한다. 커서 만료는 한 차례 처음부터 다시 받는다. 최초 기동이나 DB 적용판과 색인이 불일치하는 경우 전체 검증이 끝날 때까지 공급하지 않는다. 장애 중 기존 판의 유지 시간 상한은 없으므로 철회 감지는 다음 정상 조회까지 늦어질 수 있다.
6. POPULAR만 공급한다. 원본 인기 점수 내림차순, 동점은 상품 ID 바이트 오름차순이다. 사용자별 알레르기·상품·재료 제약을 검사한 뒤(아래 "알레르기 확인 상태") I06으로 해당 묶음의 표시 정보를 확인한다. 이미지·가격·수정판이 맞지 않으면 순서를 건너뛰지 않고 미준비로 처리한다. 개인화 계산과 다음 묶음 자동 공급은 2.4.12~13 범위다.

## 알레르기 확인 상태

2026-12-30 확정. `safetyInfoStatus`가 `INCOMPLETE`인 상품은 회원에 따라 다르게 처리한다. 인기순, 내 취향, 예약 카드 재검사에 같은 기준을 쓴다.

| 회원 | COMPLETE | INCOMPLETE |
|---|---|---|
| 알레르기 없음 | 표시 | 표시 |
| 알레르기 있음 | 해당 알레르기가 없으면 표시 | 제외 |
| 알레르기 미응답 또는 해석하지 못한 알레르기 | 미준비(503) | 미준비(503) |

- 상품 검색(WBS 2.3.4)과 같은 기준이다. 미확인 상품을 알레르기가 없는 상품으로 표시하지는 않는다.
- 알레르기를 새로 등록하면 아직 표시하지 않은 미확인 예약 카드를 즉시 무효화한다.
- 못 먹는 재료는 따로 본다. 재료 제약이 있으면 알레르기가 없어도 `ingredientInfoStatus`가 COMPLETE여야 한다.

## 상품 담당자 회신 반영

- [현재 Catalog 조회 코드](https://github.com/LGCNS-AM06-Final-TEAM4/backend/blob/develop/catalog-service/src/main/java/com/yorijori/catalog/service/RecommendationSnapshotService.java#L52-L87)에서 대체판이 있으면 200 AVAILABLE을 바로 준다. 취향서비스는 이 응답의 첫 페이지부터 검증한다. 대체판이 없고 알려준 버전이 철회된 경우 409 SNAPSHOT_REVOKED를 받는다. 별도 통지는 없으며 동기화 조회 시점에 감지한다.
- 409 철회 시 메모리 공급을 중단하고 해당 버전과 DB 적용판이 같을 때만 singleton 행을 제거한다. 일반 상품과 과거 노출·학습 근거는 유지한다. 다음 조회는 knownVersion과 knownManifestHash를 모두 생략한다. 다른 인스턴스가 이미 적용한 새 버전은 지우지 않는다. 철회로 적용판이 비면 다음 적재에서 최초 적재와 동일한 재료 제약 검사를 거친다.
- 소분류는 상품 담당자가 분류 경로를 이용한 ID 생성을 검토 중이다. 생성 규칙과 적용 일정이 확정되지 않아 취향서비스가 경로에서 자체 ID를 만들지 않는다. 재료 파일은 후보 단계이며 검수 상태가 확인되기 전에는 사용하지 않는다.

## 남은 의존사항

- 재료 제약이 있는 사용자는 ingredientInfoStatus가 COMPLETE인 상품만 허용한다. 실제 상품별 재료 연결·검수 범위와 공급 일정은 미확인이다. 소분류 null을 임의 분류로 채우지 않는다.
- 직접 등록 재료 또는 이전 사전에서 발생한 활성 스와이프 재료가 있으면 새 사전 전환을 보류한다. 기존 행동과 제약을 삭제하지 않는다. 검수 대응표를 받은 뒤 동일 ID 의미 검증, 변경 ID 전환, constraint_version 갱신, 홈·PREF-I01 일관성, 전환 중 등록·복구 검증을 완료해야 한다.
- 운영 사전 파일 및 해시, 소분류 공급, 신규 내부 호출의 배포 환경 확인이 남았다. 테스트는 합성 응답과 PostgreSQL 18을 사용한다. 실제 두 서비스 동시 기동·전체 발행판 성능을 검증한 결과로 해석하지 않는다.

## 홈 조회와 세션 저장

목록 조회와 새 카드가 필요한 범위 변경은 사용자 잠금 안에서 공급 조건을 정한 뒤 트랜잭션을 끝낸다. I06 호출 후 다시 잠그고 세션, 세대, 권한 리비전, 제약 버전과 공급 조건을 재검사한다. 명령은 저장된 응답도 다시 확인해 중복 적용을 막는다. 적용판 행을 공유 잠금으로 확인하고 안전성 검사를 통과한 결과만 반환하거나 저장한다. I06 자체가 실패하면 새 표시 정보가 필요한 요청은 여전히 미준비로 처리한다.

## 검증

리뷰 수정 후 취향서비스 테스트 151건이 모두 통과했다. PostgreSQL 18과 Catalog 테스트 대역으로 조회 실패와 발행 후 가격·수정판 변경 시 기존 판 유지, I06 대기 중 제약 변경 시 저장 거부, 동일 사용자 목록 12건이 I06을 기다리는 동안 카테고리 조회 완료를 확인했다. 아래 전체 빌드 수치는 수정 전 기록이다.

2026-12-28 Java 17 전체 Gradle 빌드 성공. 취향서비스 148건 중 CatalogSyncPostgresTest 13건을 포함해 실패·오류·생략 0건이다. 기존 결과를 재사용한 모듈을 포함하면 Java XML 합계는 857건이다. Catalog 호출은 테스트 대역을 사용했고 PostgreSQL 18은 Testcontainers로 실행했다.

Java 17과 Docker 환경에서 저장소 루트의 `./gradlew :preference-service:test --tests "*CatalogSyncPostgresTest"` 및 `./gradlew build`를 사용한다. Docker 미가동 시 PostgreSQL 테스트가 생략될 수 있으므로 XML의 skipped 수를 함께 본다.
