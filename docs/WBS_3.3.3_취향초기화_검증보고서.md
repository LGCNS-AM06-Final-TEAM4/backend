# WBS 3.3.3 취향 초기화 검증 보고서

[이슈 #447](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/447) · 2027-01-02, develop `be74e21` 기준

WBS 2.4.9에서 만든 취향 초기화(API-PREF-006)가 3.3.3 요구사항을 충족하는지, 그 뒤에 병합된 #388, #428, #429, #430, #431과 함께 써도 맞게 동작하는지 확인했다. 서비스 코드, 테스트 코드, DB, 인프라 설정은 바꾸지 않았다.

## 결론

- **3.3.3의 요구사항을 모두 충족한다.** 이번 검증에서 구현 결함은 찾지 못했다.
- preference-service 전체 빌드에서 494건이 모두 통과했다. 실패, 오류, 생략은 0건이다.
- 기존 테스트에 없는 상황은 저장소 밖 사본에 29건을 만들어 확인했고 모두 통과했다. 이 29건은 저장소에 없으므로 **CI가 지켜 주지 않는다**. 후속 작업 1번에서 다룬다.
- 배포 환경, 실제 조합 서비스 호출, 운영 데이터 규모에서는 확인하지 않았다. [미검증 항목](#미검증-항목)에 정리했다.

## 초기화 대상과 보존 대상

| 구분 | 데이터 | 초기화 뒤 |
|---|---|---|
| 삭제 | 스와이프 이력(확정, 대기, 안전 접수, 취소) | 0건 |
| 삭제 | 스와이프로 등록한 못 먹어요(`source_type='SWIPE'`)와 재매핑 결과 | 0건 |
| 삭제 | 일반 취향, 가격, 비선호 일별 집계와 상품별 기여 | 0건 |
| 삭제 | 추천 카드, 세션, 추천 판 | 0건. 이전 카드 토큰과 커서는 쓸 수 없다 |
| 재설정 | 개인화 모드, 해금 | `OFF`, `LOCKED`, 0/10 |
| 재설정 | 세대(epoch), 세션 세대 | 각각 1 증가 |
| 재설정 | 표시하지 않은 첫 해금 모달과 탭 안내 | 자격이 이미 생겼으면 `RESET_SUPPRESSED`로 종료 |
| 보존 | 온보딩 응답, 알레르기 | 그대로 |
| 보존 | 직접 등록한 못 먹는 재료(`source_type='DIRECT'`)와 재매핑 결과 | 그대로 |
| 보존 | 활성 찜 | 그대로. 새 취향으로 다시 학습하지 않는다 |
| 보존 | 보유 조미료, 직접 입력 조미료 | 그대로 |
| 보존 | 조합 서비스가 저장한 기본 인원 | 그대로. 같은 저장 요청을 다시 보내도 처음 결과를 준다 |
| 보존 | 상품 사본, 적용 중인 추천판 | 초기화가 건드리지 않는다 |

해제한 찜의 이력은 지운다. 이전 명령의 키와 해시는 중복 실행을 막으려고 남기고 카드가 담긴 응답 본문은 비운다.

## 요구사항별 결과

근거의 "기존"은 저장소에 있는 테스트라 CI가 계속 확인한다. "추가"는 이번에만 실행한 검증이며 번호는 [추가 검증](#추가-검증) 표를 가리킨다. 구현 파일은 `preference-service/src/main/java/com/yorijori/preference` 아래에 있다.

### 1. 초기화 기능

| 요구사항 | 결과 | 구현 | 기존 | 추가 |
|---|---|---|---|---|
| API-PREF-006 동작 | 충족 | `controller/ResetController`, `service/ResetService` | `ResetPostgresTest` 17건 | |
| 스와이프 이력 삭제 | 충족 | `ResetRepository.clearBehavior` | `SwipePostgresTest.resetAfterRealSwipeClearsPendingSafetyAndFencesOldCommand` | A2 |
| 스와이프 못 먹어요 삭제 | 충족 | 위와 같음 | 위와 같음. 대기 중인 제약과 안전 접수 상태를 모두 확인 | A2, B1 |
| 일반, 가격, 비선호 집계 초기화 | 충족 | 위와 같음, `cleared` | `preservesProfilePantryActiveWishAndGuideHistory` | A2 |
| 개인화 모드 해제, 0/10 | 충족 | `ResetRepository.advance` | `replayIsCheckedBeforeEpochButNeverBeforeWithdrawal` | A1 |
| 카드, 세션 무효화 | 충족 | `clearBehavior`, `advance` | `resetAfterRealSwipe...` | A3 |

### 2. 데이터 보존

| 요구사항 | 결과 | 기존 | 추가 |
|---|---|---|---|
| 온보딩 응답 | 충족 | 프로필 판만 확인 | A2에서 행 전체를 비교 |
| 알레르기 | 충족 | `preservesProfilePantryActiveWishAndGuideHistory` | A2 |
| 직접 등록 재료 | 충족 | 위와 같음, `sameDirectIngredientRemainsWithoutDuplicateSafetyChange` | A2, B1, B2 |
| 찜 | 충족 | 위와 같음, `CombinationContextPostgresTest.newActivityStartsAboveResetFence...` | A2, C1 |
| 보유 조미료, 직접 입력 조미료 | 충족 | `preservesProfilePantryActiveWishAndGuideHistory` | A2 |
| 기본 인원 | 충족 | `HouseholdSizePostgresTest.resetKeepsSizeAndCommandResult` | A2, A8 |

같은 재료를 직접 등록과 스와이프로 모두 등록했으면 직접 등록만 남고 계속 제외된다.

### 3. 연관 기능

| 요구사항 | 결과 | 구현 | 기존 | 추가 |
|---|---|---|---|---|
| 이전 세대 요청 차단 | 충족 | 각 서비스의 `STALE_EPOCH` 검사 | 스와이프 재전송, 집계 재구축 | A3에서 18가지 요청 |
| 비동기 추천 결과 폐기 (#428) | 충족 | `HomeCards.publish`, `HomeNavigation.validate` | `CatalogSyncPostgresTest.delayedRefreshCannotOverwriteNewState[RESET]` | A4, A5, A6 |
| 추천 이유 조회 차단 (#429) | 충족 | `RecommendationReasonRepository.origin` | `RecommendationReasonPostgresTest.resetInvalidatesEveryToken` | A3 |
| 재매핑 뒤 초기화 (#388) | 충족 | `ResetService`, `IngredientRemapService` | 초기화가 먼저인 경우와 무작위 동시 실행 | B1, B2, B3 |
| 상품 변경 이벤트 (#430) | 충족 | `ProductChangeRepository` | 초기화와 함께 확인하는 테스트 없음 | C1, C2 |
| 기본 인원 (#431) | 충족 | `HouseholdSizeRepository.saveReceipt` | `resetKeepsSizeAndCommandResult` | A2, A8 |
| 좋아요 10개로 재해금 | 충족 | `SwipeService.apply`, `HomeNavigation.switchScope` | 점수 계산만 모의 객체로 확인 | A1 |
| 중복 요청, 동시 요청 | 충족 | 명령별 잠금, 사용자 행 잠금 | `twoDifferentCommandsForSameEpochAdvanceOnlyOnce`, `duplicateInFlightUsesSameAdvisoryLock` | A7, A8 |
| 회원탈퇴와의 경합 | 충족 | `ResetService`의 탈퇴 확인 | `WithdrawalPostgresTest.concurrentResetBehaviorAndRebuildStayConsistent` 8회 반복 | A8 |

## 재해금과 안내

초기화한 뒤 좋아요를 다시 모으면 확정된 좋아요가 10개일 때 해금된다. 스와이프는 다음 행동을 할 때 확정되므로, 오른쪽으로 10번 넘긴 시점은 9/10이고 11번째 행동에서 10/10이 된다. 9/10에서는 내 취향 전환이 `PERSONAL_LOCKED`로 거부된다.

초기화한 회원의 일반 취향 집계와 추천 카드 순서는 같은 행동을 한 신규 회원과 같았다. 초기화 전 행동이 섞이지 않는다.

첫 해금 모달은 초기화 시점에 따라 다르다.

| 초기화 시점 | 재해금 때 첫 해금 모달 |
|---|---|
| 해금하기 전 | 나온다. 첫 해금이기 때문이다 |
| 해금했지만 모달을 아직 보지 않음 | 나오지 않는다 |
| 모달을 이미 봄 | 나오지 않는다 |

두 번째 경우의 회원은 이 모달을 한 번도 보지 못한다. [WBS 2.4.9 문서](WBS_2.4.9_취향초기화_1차.md)에 적힌 정책과 같은 동작이므로 결함으로 보지 않았다.

## 추가 검증

기존 테스트 클래스의 준비 코드에 시나리오를 더해 실행했다. 모두 실제 PostgreSQL을 쓰고, 상품 서비스의 응답만 대역이다.

| 번호 | 바탕 클래스 | 시나리오 | 확인한 결과 | 건수 |
|---|---|---|---|---:|
| A1 | `RecommendationStabilityPostgresTest` | 세 시점(해금 전, 모달 표시 전, 표시 후)에 각각 초기화하고 좋아요 10개를 다시 확정한다. 신규 회원도 같은 행동을 한다 | 위 "재해금과 안내"와 같음 | 3 |
| A2 | 〃 | 알레르기, 직접 등록 재료, 조미료 2종, 기본 인원 7명, 찜을 저장하고 좋아요, 싫어요, 비싸요, 그냥 별로예요, 못 먹어요를 실행한 뒤 초기화한다 | 삭제 대상 8개 테이블이 0건. 보존 대상은 행 전체가 같음. 조합용 취향 조회(PREF-I01)의 인원은 7명. 이전 찜을 해제해도 새 집계가 생기지 않음 | 1 |
| A3 | 〃 | 초기화 직후와 새 세션을 연 뒤에 각각 이전 세대 요청 18가지와 기본 인원 재전송을 보낸다 | 아래 표. 요청 전후 회원의 모든 행이 같음 | 2 |
| A4 | 〃 | 추천 계산이 상품 조회를 기다리는 동안 초기화하고 새 세션을 연 다음 조회를 끝낸다 | 이전 계산은 폐기. 새 세션의 카드와 토큰은 그대로 | 1 |
| A5 | 〃 | 계산이 실패해 재시도를 기다리는 동안 초기화한다 | 재시도가 카드를 만들지 않고 끝남 | 1 |
| A6 | 〃 | 세션 열기, 분류 전환, 카드 더 받기의 계산 도중에 초기화한다 | `STALE_REVISION`, `STALE_EPOCH`, `STALE_SCOPE`. 세션과 카드가 생기지 않음 | 3 |
| A7 | 〃 | 같은 초기화 명령 6개를 동시에 보낸다. 3회 반복 | 세대는 한 번만 증가. 나머지는 `COMMAND_IN_PROGRESS`, 다시 보내면 처음 결과 | 3 |
| A8 | 〃 | 사용자 행의 대기 순서를 고정하고 스와이프, 찜, 기본 인원, 조미료, 탈퇴를 초기화 앞과 뒤에 각각 실행한다 | 아래 표 | 10 |
| B1 | `IngredientRemapPostgresTest` | 재료판을 바꾼 뒤 초기화한다. 직접 등록과 스와이프가 같은 새 ID로 합쳐진 회원도 포함한다 | 직접 등록의 원본과 재매핑 결과가 그대로 유효. 스와이프 제약만 삭제 | 1 |
| B2 | 〃 | 새 ID를 정하지 못해 추천이 멈춘 회원을 초기화한다 | 원인이 스와이프 제약이면 추천이 다시 나오고, 직접 등록이면 계속 멈춤 | 1 |
| B3 | 〃 | 재료판 전환이 진행 중일 때 초기화한다 | 전환이 끝날 때까지 기다린 뒤 새 판 기준으로 초기화 | 1 |
| C1 | `ProductChangedPostgresTest` | 찜한 상품의 삭제 이벤트와 다른 상품의 품절 이벤트를 받은 뒤 초기화한다. 이후 새 이벤트, 중복, 이전 판 이벤트를 보낸다 | 상품 사본과 찜은 그대로. 새 세션에서 두 상품 제외. 이벤트가 회원 데이터를 바꾸지 않음 | 1 |
| C2 | 〃 | 초기화와 이벤트 반영 중 한쪽을 커밋하지 않은 채 다른 쪽을 실행한다 | 서로 기다리지 않고 끝남 | 1 |

**A3. 이전 세대 요청의 응답**

| 요청 | 응답 |
|---|---|
| 스와이프(재전송, 새 명령), 되돌리기, 못 먹어요, 안전 제외 완료 | `STALE_EPOCH` |
| 화면 전환(재전송, 새 명령), 카드 표시(재전송, 새 명령), 인기순 목록 | `STALE_EPOCH` |
| 찜 추가(재전송, 새 명령), 찜 해제, 이전 세대 번호로 초기화 | `STALE_EPOCH` |
| 카드 조회 | `STALE_SCOPE` |
| 추천 이유 조회 | `REASON_NOT_FOUND` |
| 안내 표시 기록 | `STALE_CLAIM` |
| 집계 재구축(내부) | 예외로 중단 |
| 기본 인원 저장 재전송 | 처음 결과를 반환. 세대와 무관한 데이터라 정상이다 |

**A8. 초기화와 다른 요청의 순서**

| 함께 온 요청 | 그 요청이 먼저 | 초기화가 먼저 |
|---|---|---|
| 스와이프 | 저장된 뒤 초기화로 삭제 | `STALE_EPOCH` |
| 찜 추가 | `STALE_EPOCH` | `STALE_EPOCH` |
| 기본 인원, 조미료 저장 | 저장되고 유지 | 저장되고 유지 |
| 탈퇴 차단 기록 | 초기화가 `ACCOUNT_BLOCKED` | 초기화 완료 후 차단. 재전송도 `ACCOUNT_BLOCKED` |

찜 추가는 상품을 조회하기 전과 후에 사용자 행을 따로 잠근다. 먼저 시작해도 그 사이에 초기화가 끝나면 거부되고 찜은 저장되지 않는다. 클라이언트는 새 세대로 다시 요청해야 한다.

## 실행 환경과 결과

| 항목 | 값 |
|---|---|
| 기준 커밋 | `be74e21ef6a91f9887a57777e658319357f36d97` |
| 병합 커밋 | #388 `2c48b8f`, #428 `43c9160`, #429 `ebdddf7`, #430 `be74e21`, #431 `b077567` |
| Java | Temurin 17.0.20 |
| Docker | 28.5.1 (Windows 11, Docker Desktop) |
| 테스트 컨테이너 | `postgres:18-alpine`(PostgreSQL 18.7), `valkey/valkey:8.1`. 테스트마다 새로 만들고 끝나면 지운다 |

| 실행 | 전체 | 통과 | 실패 | 오류 | 생략 |
|---|---:|---:|---:|---:|---:|
| preference-service 전체 빌드 | 494 | 494 | 0 | 0 | 0 |
| 추가 검증 | 29 | 29 | 0 | 0 | 0 |

- 두 실행 모두 테스트 JVM을 4개로 나누고 JVM 메모리를 768MB로 정했다. 저장소의 기본 설정은 1개다.
- 추가 검증의 첫 실행은 5건이 실패했다. 숫자 타입 비교 오류 3건, 찜 추가의 이중 잠금을 반영하지 않은 기대값 1건, 테스트용 조미료 대응 설정 누락 1건으로 모두 검증 코드의 문제였다. 고친 뒤 29건을 전부 다시 실행했다.

주요 클래스의 결과는 다음과 같다. 모두 실패와 생략이 없다.

| 클래스 | 건수 | 클래스 | 건수 |
|---|---:|---|---:|
| `ResetPostgresTest` | 17 | `RecommendationStabilityPostgresTest` | 9 |
| `SwipePostgresTest` | 46 | `RecommendationReasonPostgresTest` | 41 |
| `WithdrawalPostgresTest` | 53 | `IngredientRemapPostgresTest` | 50 |
| `HouseholdSizePostgresTest` | 45 | `ProductChangedPostgresTest` | 31 |
| `CombinationContextPostgresTest` | 20 | `CatalogSyncPostgresTest` | 39 |

## 재현 방법

Java 17과 Docker가 필요하다. 저장소 맨 위에서 실행한다. Docker가 꺼져 있으면 PostgreSQL 테스트가 실패하지 않고 생략되므로 반드시 생략 건수를 확인한다.

```bash
git switch --detach be74e21
./gradlew :preference-service:build --no-build-cache
```

초기화와 직접 관련된 테스트만 실행할 때:

```bash
./gradlew :preference-service:test --rerun \
  --tests '*ResetPostgresTest' --tests '*HouseholdSizePostgresTest' \
  --tests '*SwipePostgresTest' --tests '*WithdrawalPostgresTest' \
  --tests '*RecommendationReasonPostgresTest' --tests '*IngredientRemapPostgresTest' \
  --tests '*CatalogSyncPostgresTest' --tests '*ProductChangedPostgresTest'
```

결과 XML은 `preference-service/build/test-results/test`에 생긴다. 각 파일 첫 줄의 `tests`, `skipped`, `failures`, `errors`를 본다.

```bash
grep -h '<testsuite ' preference-service/build/test-results/test/*.xml
```

추가 검증은 저장소를 다른 폴더에 복사하고 표의 바탕 클래스에 시나리오를 테스트 메서드로 더해 재현한다.

1. A와 C는 회원을 만들고 `HomeService`, `SwipeService`, `WishService`로 실제 행동을 쌓은 뒤 `ResetService.reset`을 호출한다. B는 바탕 클래스의 `register`로 제약을 넣고 `apply`로 재료판을 바꾼다.
2. 계산 도중의 상황(A4~A6)은 바탕 클래스의 `duringDisplay`에서 대기, 예외, 초기화를 실행해 만든다.
3. 순서를 고정하는 상황(A8)은 한 트랜잭션이 사용자 행을 잠근 상태에서 두 요청을 차례로 보내고, `pg_stat_activity`에서 대기 수가 늘어난 것을 확인한 다음 잠금을 푼다.
4. 변경 여부는 `user_id` 열이 있는 모든 테이블의 행을 요청 전후로 비교한다.
5. A2는 `preference.context.seasonings`에 테스트용 조미료 대응을 한 건 넣어야 PREF-I01을 읽을 수 있다.

## 미검증 항목

- **배포 환경**: Gateway를 거친 호출, AWS의 RDS와 Valkey, 여러 서버가 함께 도는 상황은 실행하지 않았다. 추천 재계산 대기열은 서버 메모리에 있다. 다른 서버의 늦은 결과도 DB에서 세대를 비교해 막는 구조지만 서버 두 대로 실행하지는 않았다.
- **조합 서비스 연동**: 기본 인원은 취향 서비스의 저장과 조회만 확인했다. 조합 서비스가 실제로 저장하고 초기화 뒤 다시 읽는 과정은 실행하지 않았다. 초기화 전에 만들어진 조합 결과를 어떻게 다루는지도 이번 범위가 아니다.
- **상품 이벤트 구독**: `PRODUCT_CHANGED_SUBSCRIBE_ENABLED`의 기본값이 `false`다. 테스트에서는 켜고 확인했지만 배포 환경에서 켠 상태는 확인하지 않았다.
- **탈퇴 순서 고정(A8)**: 탈퇴 차단 기록을 DB에 직접 넣었다. 실제 탈퇴 처리와의 동시 실행은 기존 테스트가 순서를 정하지 않고 확인한다.
- **화면**: 확인 창, `STALE_EPOCH`를 받은 뒤의 재조회, 안내 표시는 프런트엔드에서 확인해야 한다.
- **성능**: 행동이 많이 쌓인 회원의 초기화 시간은 재지 않았다.

## 후속 작업

결함으로 분리할 이슈는 없다. 아래는 제안이며 이 문서에서 처리하지 않았다.

1. 추가 검증 가운데 회귀 위험이 큰 A1(재해금), A3(이전 세대 요청), B1과 B2(재매핑 뒤 초기화), C1(상품 이벤트)을 저장소 테스트로 옮긴다.
2. 배포 환경에서 초기화를 한 번 실행해 세대 증가, 0/10, 이전 세션 거부, 보존 데이터를 확인한다.
3. 조합 서비스에서 기본 인원을 저장하고 초기화한 뒤, 다음 조합이 같은 인원으로 시작하는지 확인한다.
4. 상품 이벤트 구독을 켤 때 품절, 삭제 상품이 초기화 뒤 새 카드에 나오지 않는지 확인한다.
5. 해금 모달을 보기 전에 초기화한 회원에게 재해금 모달을 보여 줄지 기획에서 확인한다. 현재 정책은 보여 주지 않는 것이다.
