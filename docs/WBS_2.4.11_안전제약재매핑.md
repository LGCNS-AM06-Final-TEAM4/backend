# WBS 2.4.11 · 못 먹는 재료 제약 재매핑

재료사전이 바뀔 때 사용자의 못 먹는 재료를 승인된 대응표로만 새 ID에 옮기고, 옮길 수 없는 사용자만 추천 공급을 멈춘다. 취향서비스 로컬 구현이며 합성 데이터로만 확인했다. 공유 API 명세서와 ERD 원본은 바꾸지 않았다.

- 상품서비스가 재료판을 싣는 조건: [CAT-I05 재료판](WBS_2.4.11_CAT-I05_재료판.md)
- 대응표 파일 형식과 판정 규칙: [재료 대응표](WBS_2.4.11_재료대응표.md)
- [추천판 적재](WBS_2.4.11_추천판적재.md)의 "활성 재료 제약이 있으면 새 사전 전환을 보류한다"는 이 문서로 대체한다. 이제 전환은 하고 해당 사용자만 멈춘다.

## 결과가 갈리는 기준

| 상황 | 추천판 | 사용자 |
| --- | --- | --- |
| 대응표 파일을 읽을 수 없음, 승인 해시·형식·상태 오류, 대응표의 판과 받은 재료판이 다름, 추천판 상품에 대상판에서 활성이 아닌 재료가 있음 | 전환하지 않고 기존 판 유지 | 그대로 |
| 적용 중인 재료판의 대응표가 위와 같이 잘못됨(다시 시작한 뒤) | 그대로 제공 | 이미 옮긴 결과와 버전은 그대로. 미해결은 미해결로 남음 |
| 지금 재료판과 상관없는 판의 대응표를 미리 둠 | 같은 재료판이거나 적용판이 비어 있으면 그대로 제공. 재료판이 바뀌면 전환하지 않음 | 그대로 |
| 전환 중 저장 실패나 잠금 경합 | 상품·제약·버전까지 모두 되돌리고 다음 동기화 때 재시도 | 그대로 |
| 모든 제약을 옮김 | 전환 | 새 ID로 계속 제공 |
| 분리, 의미 변경, 삭제, 대응 누락, 승인 부족, 등록 재료판 모름, 연결된 행동이 끊김 | 전환 | 그 사용자만 멈춤 |
| 대응표 설정이 없음 | 전환 | 재료판이 달라진 제약이 있는 사용자만 멈춤 |
| `ingredientReleaseVersion`이 없음 | 전환 | 재료 제약이 있는 사용자를 모두 멈춤. 상품이 `COMPLETE`여도 같다 |
| 재료 제약이 없음 | 전환 | 영향 없음 |

"멈춤"은 다음을 뜻한다.

- 홈의 카드, 범위 변경, 요약, 스와이프는 503이다. 저장된 카드나 재전송한 범위 변경의 이전 응답도 돌려주지 않는다. 상품 소진으로 처리하지 않는다.
- PREF-I01은 503 `CONTEXT_NOT_READY`다. 로그의 이유는 `INGREDIENT_DICTIONARY_MISMATCH`다. AI의 기존 주의 안내와 교체 동작은 바꾸지 않았다.
- 일반 상품 검색에 쓰는 알레르기 조회는 정상이다.
- EVT-003에는 옮기지 못한 원본 ID도 넣는다. 이벤트에 준비 여부 필드가 없어서, 빼면 제약이 풀린 것으로 보인다.

## 버전과 저장

재료판은 CAT-I05 manifest의 `ingredientReleaseVersion`이다. 속성 사전 버전이나 `manifestHash`로 추정하지 않는다. `manifestHash`는 `items`만의 해시라 재료판이 바뀌거나 없어져도 같을 수 있다.

`V3__ingredient_release.sql`은 추가만 한다. **ERD 원본 반영은 별도 승인이 필요하다.**

| 대상 | 전 | 후 |
| --- | --- | --- |
| `catalog_replica_state.ingredient_release_version` | 없음 | 지금 적용한 재료판. 모르면 NULL |
| `user_constraint.mapping_dictionary_version` | 직접 입력 알레르기의 사전 버전 | 재료 행에서는 등록할 때의 재료판. 모르면 NULL. 열은 그대로다 |
| `user_constraint_ingredient` | 없음 | 제약마다 현재 적용 결과 한 행(원천판·원천 ID·대상판·대상 ID·근거·중단 이유) |
| `user_constraint.status` | `ACTIVE` | 재확인한 원본은 `SUPERSEDED`로 남긴다 |

- 전환은 `user_constraint`와 `swipe_action`을 바꾸지 않는다. 적용 결과는 `user_constraint_ingredient`에만 쓴다.
- 적용 결과의 대상판이 지금 재료판과 같고 중단 이유가 없을 때만 유효하다. 행이 없으면 미해결이다.
- 적용 결과는 현재 값만 남긴다. 과거 전환 이력이 필요하면 키를 제약 ID와 대상판으로 넓혀야 한다.
- 등록 재료판은 온보딩과 프로필 수정에서는 선택지를 검수한 재료판, 스와이프에서는 카드가 처음 노출됐을 때의 재료판이다.

## 전환 순서

1. 추천판 전체를 받아 기존 검증을 마친다.
2. 대응표가 추천판 상품의 재료를 모두 활성으로 담고 있는지 대조한다(`verifyTarget`, 이전 판으로 돌아갈 때는 `verifySource`). 재료판이 바뀌는데 틀리면 여기서 끝난다. 재료판이 그대로면 이미 옮긴 재료까지 함께 대조하고, 틀리면 그 대응표만 쓰지 않는다.
3. 한 트랜잭션에서 상품 사본을 저장하고, 재료 제약이 있는 사용자 행을 ID 순서로 잠근 뒤 적용판 행을 잠근다.
4. 사용자마다 활성 제약 전부를 한 번에 판정한다(`judge`, 이전 판으로 돌아갈 때는 `rollback`).
5. 유효 결과가 달라진 사용자만 `constraint_version`, `authority_revision`과 프로필 버전(`onboarding.revision`)을 올리고, 아직 보여 주지 않은 카드를 버리고, EVT-003을 남긴다.
6. 적용판을 바꾸고 커밋한다. 메모리 색인은 커밋 뒤에 바꾼다.

철회 뒤 첫 적용과 속성 사전 변경에서는 재료 제약이 있는 모든 사용자의 버전을 올린다. 이미 보여 준 카드, 행동 신호, 취향 집계와 체크포인트는 바꾸지 않는다.

대조를 마친 재료판에만 대응표를 쓴다. 다시 시작한 뒤 첫 동기화 전에 들어온 이전 판 등록은 미해결로 남고 첫 동기화에서 함께 풀린다.

온보딩, 프로필 수정, 스와이프 제외는 같은 순서(사용자 행 → 적용판 행)로 잠그고 저장한 뒤 바로 지금 재료판에 맞춘다. 그래서 이전 판 카드로 늦게 들어온 제외도 새 판으로 옮겨지거나 미해결로 남는다. 탈퇴 처리 중이거나 끝난 사용자, Reset 이전 세대의 스와이프 제약은 판정하지 않는다.

`IngredientRemapService.survey(대상판)`은 아무것도 바꾸지 않고 사용자 수, 상태별·이유별 제약 수를 센다. 전환할 때도 같은 집계를 로그에 남기며 사용자 ID는 넣지 않는다.

## 다시 제공하는 방법

| 방법 | 동작 |
| --- | --- |
| 같은 재료판의 대응표 보완 | 새 파일과 해시로 다시 시작하면 첫 동기화에서 미해결 사용자만 풀린다. 이미 옮긴 제약과 그 사용자의 버전은 그대로다 |
| 프로필 수정(PREF-005) | 화면에 보이던 재료와 다른 재료를 고르면 직접 등록 제약이 바뀐다. 보이던 ID와 이름을 그대로 보내면 바꾸지 않은 것으로 보고 계속 멈춘다 |
| 재확인 | `ProfileService.unresolved`, `reconfirm`. 스와이프 제약도 된다. **공개 API는 승인 전이라 내부 코드만 있다** |
| Reset | 스와이프 제약이 없어진다. 직접 등록 제약은 남는다 |

### 대응표를 보완하는 절차

1. 대상판의 `activeIds`를 재료사전 파일의 승인 재료 전체와 대조하고 새 파일과 해시를 승인받는다.
2. 모든 인스턴스에 같은 파일을 두고 `PREFERENCE_INGREDIENTMAPPING_FILE`, `_SHA256`을 바꾼 뒤 **다시 시작한다.** 떠 있는 동안 파일만 바꾸면 읽지 않고, 추천판이 "변경 없음"이면 제약도 다시 판정하지 않는다.
3. 첫 동기화 로그를 본다. `Ingredient constraints remapped`의 `unresolvedUsers`가 줄고 `changedUsers`가 풀린 사용자 수와 같으면 끝이다.
4. `적용 중인 재료판과 맞지 않아 재료 대응표를 쓰지 않습니다`가 나오면 파일이 잘못된 것이다. 기존 결과는 그대로이고 새로 풀린 사용자는 없다. 고친 파일로 1부터 다시 한다.

파일을 빼거나 이전 파일로 되돌려도 이미 옮긴 결과는 남는다. 다음 전환용 파일로 바꾸면 지금 판의 미해결은 더 풀리지 않으므로 보완을 먼저 끝낸다. 읽을 수 없는 파일이 설정된 채 추천판이 철회되면 새 추천판도 적용되지 않으니 바로 파일을 고치거나 설정을 비운다.

- d1→d2에서 풀리지 않은 제약은 d2→d3 대응표로 풀리지 않는다. d2에서 정한 재료가 없기 때문이다. d1→d3 대응표나 재확인이 필요하다.
- 보완한 대응표의 결과가 이미 적용한 결과와 다르면 덮어쓰지 않고 `EVIDENCE_CONFLICT`로 멈춘다. 파일 설정을 빼거나 다음 판의 대응표로 바꿔도 멈춘 상태가 유지된다.
- 이미 적용한 결과가 부정돼 멈춘 제약(`EVIDENCE_CONFLICT`, 나중에 `SPLIT`으로 바뀐 경우 등)은 같은 두 판의 대응표로 다시 판정해 결과가 맞거나, 등록 당시 재료판으로 돌아갈 때만 풀린다.
- 재료 표시나 유효성이 바뀌면 프로필 버전도 오른다. 그 전에 연 화면으로 저장하면 409 `VERSION_CONFLICT`이고, 다시 조회한 뒤 저장해야 한다.
- 선택지와 적용판의 재료판이 달라 보낸 ID가 화면의 재료와 선택지의 다른 재료를 함께 뜻하면, 보이던 목록을 그대로 보낸 경우만 받고 나머지는 503 `SAFETY_CONTEXT_NOT_READY`로 거절한다. 재료판이 철회된 동안 옮긴 재료가 있는 사용자의 재료 변경도 같다. **재료판을 바꾸면 온보딩 선택지도 바로 같은 판으로 맞춘다.**
- 프로필 수정에서 보내온 목록이 조회 화면과 같으면 원본을 바꾸지 않는다. 선택지가 이전 판이어도 그 ID를 다른 재료로 옮겨 읽지 않는다. 나뉜 재료의 ID와 이름이 그대로면 사용자가 다시 골라도 구분할 수 없으므로 재확인 API나 대응표 보완이 있어야 풀린다.
- 이전 재료판으로 돌아가면 원래 쓰던 ID로 복원한다. 병합된 재료도 다시 나뉜다. 새 판에서 등록한 제약은 역방향 대응표를 따로 승인받아야 옮긴다.

### 승인이 필요한 공개 API 제안 (미구현)

스와이프로 생긴 미해결 제약은 지금 공개 API로 재확인할 수 없다. 새 주소 없이 기존 프로필 API에 선택 필드만 하나씩 더하는 안이다.

| `/api/v1/preferences/me` | 전 | 후 |
| --- | --- | --- |
| `GET` 응답 | `cannotEatEntries`에 등록 당시 ID와 이름만 있어 미해결인지 알 수 없다 | `unresolvedCannotEatEntries`: `[{constraintId, source, name}]`. 없으면 빈 배열 |
| `PATCH` 요청 | `cannotEatSemanticIds`는 직접 등록만 바꾼다 | `cannotEatReconfirmations`: `[{constraintId, semanticIds}]`. 생략하면 지금과 같다 |

```json
{"cannotEatReconfirmations": [{"constraintId": "…", "semanticIds": ["S1", "S2"]}]}
```

- 기존 `If-Preference-Profile-Version`과 `Idempotency-Key`를 그대로 쓴다. 본인의 미해결 재료 제약이 아니면 400, 선택지의 재료판이 지금 판과 맞지 않으면 503이다.
- 원본은 `SUPERSEDED`로 남기고 행동 기록과 취향 집계는 바꾸지 않는다. 다시 고른 재료는 같은 스와이프 출처로 저장하므로 Reset하면 함께 지워진다.
- 지금 내부 `reconfirm`은 재료 하나만 받는다. 여러 개를 받으려면 승인 뒤 고쳐야 한다. DB 변경은 필요 없다.
- 이전 서버는 모르는 필드를 거부하므로 서버를 먼저, 화면을 나중에 배포한다. 되돌릴 때는 반대로 한다.

결정할 것:

1. 이 안대로 기존 API를 넓힐지. 권장한다. 화면 변경과 새 오류 처리가 가장 적다.
2. 나뉜 재료를 여러 개 고를 수 있게 할지. 권장한다. 하나만 받으면 나머지 재료의 제외가 풀린다.
3. "이제 먹을 수 있음"으로 해제하는 것을 허용할지. 권장하지 않는다. 안전 제약을 지우는 새 기능이므로 따로 정한다.
4. 온보딩 선택지에 없는 재료는 어떻게 할지. 지금 선택지에서만 고르면 맞는 재료가 없는 사용자는 계속 멈춘다. 재료 검색을 열지, 대응표 보완을 기다리게 할지 정한다.
5. 홈이 503일 때 재확인 화면으로 어떻게 보낼지. 지금 오류 코드로는 일시적 준비 중과 구분되지 않는다. 화면이 503을 받으면 프로필을 조회해 `unresolvedCannotEatEntries`를 보는 방법을 권장한다.

## 설정

| 속성 | 환경 변수 | 뜻 |
| --- | --- | --- |
| `preference.ingredient-mapping.file`, `.sha256` | `PREFERENCE_INGREDIENTMAPPING_FILE`, `_SHA256` | 정방향 대응표와 승인 해시 |
| `preference.ingredient-mapping.reverse-file`, `.reverse-sha256` | `PREFERENCE_INGREDIENTMAPPING_REVERSEFILE`, `_REVERSESHA256` | 역방향 대응표. 정방향과 판이 정반대여야 한다 |
| `preference.onboarding.ingredient-release-version` | `PREFERENCE_ONBOARDING_INGREDIENTRELEASEVERSION` | 온보딩 재료 선택지를 검수한 재료판 |

모두 기본값은 비어 있다. 파일은 시작할 때 한 번 읽는다. 읽지 못해도 서비스는 뜨고, 재료판이 바뀌는 전환과 적용판이 비었을 때의 첫 적용만 막는다. 정방향 파일은 한 쌍만 설정하므로 재료판을 연속으로 바꿀 때는 전환마다 파일을 바꾼다. `infra`의 환경 변수 전달은 추가하지 않았다.

## 배포와 복구

1. ERD와 CAT-I05 선택 필드를 승인받는다.
2. 취향서비스를 배포한다(V3 포함). **등록 재료판을 모르는 기존 재료 제약 사용자는 이때부터 멈춘다.** 먼저 해당 사용자 수를 확인하고 안내나 근거 확인 방법을 정한다.
3. 상품서비스를 배포한다. 기본 설정에서는 필드가 나가지 않는다.
4. 승인된 재료사전, 온보딩 선택지와 그 재료판, 대응표를 준비해 `survey`로 영향을 확인한다. 지금은 `survey`를 부르는 운영 명령이 없다.
5. 상품서비스에 재료를 적재하고 `SEARCH_INGREDIENT_DATA_READY=true`로 바꾼다.

복구할 때는 이전 재료판이 실린 추천판을 먼저 다시 적용한다. 대응표 설정은 그대로 둔다. **새 재료판을 적용한 채 취향서비스만 이전 코드로 되돌리면 안 된다.** 이전 코드는 등록 원본 ID를 새 재료판에 그대로 비교한다. 이전 재료판으로 돌아갈 수 없으면 추천 적재를 끄고 적용판을 비운다. V3의 열과 표는 이전 코드가 읽지 않으므로 남겨 둔다.

## 한계

- 승인된 재료사전과 대응표가 없어 운영에서 켤 수 없다. 미승인 후보 474종은 쓰지 않았다.
- 두 서비스를 함께 띄우지 않았다. 상품서비스의 필드 발행과 취향서비스의 수신을 각각 시험했다.
- 영향받는 사용자를 한 트랜잭션에서 모두 잠근다. 사용자가 많을 때의 시간은 재지 않았다.
- 여러 취향서비스 인스턴스가 서로 다른 대응표로 떠 있으면 먼저 적용한 결과가 남고, 충돌하면 그 사용자가 멈춘다. 대응표를 바꿀 때는 모든 인스턴스에 같은 파일을 준다.
- 유효 ID가 그대로인 사용자의 준비 카드는 재매핑 단계에서 버리지 않는다. 이 카드는 기존 추천판 검사로 거른다.

## 확인

Java 17, PostgreSQL 18(Testcontainers), `./gradlew build --max-workers=2`

| 확인한 것 | `IngredientRemapPostgresTest` |
| --- | --- |
| 유지·변경·병합, 네 상태, 원본 보존, 영향 조사 | `convertsEveryStateAndKeepsOriginals` |
| 분리·의미 변경·삭제·승인 부족·누락은 그 사용자만 503 | `unresolvedMeaningStopsOnlyThatUser` |
| 등록 재료판 모름, 끊긴 행동, 제약 없는 최초 적재 | `unknownOriginAndBrokenSource…`, `firstLoadWithoutConstraints…` |
| 대응표 전체 오류는 기존 판 유지 | `wholeMappingErrorKeepsPreviousRelease` |
| 저장 실패 때 전체 되돌림 | `failedRemapRollsBackReleaseProductsAndUsers` |
| `items` 해시가 같은 재료판 변경과 누락 | `sameItemHashStillDetectsChangedAndRemovedRelease` |
| 적용 중인 판의 잘못된 보완표, 첫 동기화 전 등록 | `wrongSupplementForTheAppliedRelease…`, `registrationJudgedBeforeVerification…` |
| 변경 없음 응답, 직접 적용, 재시작의 차이 | `unchangedResponseDoesNotRemapUntilRestart` |
| 다음 전환용 대응표를 미리 둔 재시작과 철회 | `mappingPlacedForALaterRelease…` |
| 철회와 재적용 | `revokedReleaseStopsSupplyAndReturnsWithTheSameResult` |
| d1→d2→d3 | `unresolvedAtSecondReleaseIsNotSolvedByTheNextMapping` |
| 같은 판 보완, 충돌, 이전 판 복구 | `supplementedMapping…`, `conflictingRevision…`, `rollbackRestoresOldIds…` |
| 부정된 결과를 다음 대응표나 복구 중 충돌 뒤에 다시 쓰지 않음 | `stoppedConstraint…`, `conflictFoundWhileRollingBack…` |
| 조회한 목록을 그대로 저장(나뉜 재료, 이전 판 선택지) | `savingTheShownList…` |
| 이전 판 선택지의 모호한 추가, 전환 전에 연 화면, 철회 중 저장 | `addingAnIngredient…`, `screenOpenedBefore…`, `ingredientChangeWaits…` |
| 재확인, 프로필 저장, 온보딩, 늦은 등록, 스와이프 | `patchAndReconfirm…`, `savingTheShownProfile…`, `onboardingRecords…`, `lateRegistration…`, `swipeExclusion…` |
| 카드 폐기와 체크포인트 보존 | `switchDiscardsPreparedCardsButKeepsExposureAndBehaviour` |
| 탈퇴·Reset 제외, 등록·수정·Reset·탈퇴와 동시 전환 | `withdrawnUsers…`, `switchWaitsForRegistration…`, `profileResetWithdrawalAndSwitch…` |

같은 판 대응표 대조를 보완한 뒤 취향서비스 `build`를 다시 실행해 329건이 모두 통과했다. 다른 모듈은 다시 실행하지 않았다.

리뷰에서 재현한 세 경우(나뉜 재료의 저장, 부정된 결과의 재사용, 이전 판 선택지)를 고친 뒤 취향서비스 `build`를 다시 실행해 335건이 실패와 생략 없이 통과했다. 새 테스트 5건은 고치기 전 코드에서 실패한다.

develop을 합치고 두 번째 리뷰(이전 판 선택지의 모호한 추가, 전환 전에 연 화면)를 고친 뒤 취향서비스 342건과 상품서비스 238건이 실패와 생략 없이 통과했다.

보완 전 2026-12-30 전체 결과(Java XML 기준): 취향서비스 323건, 상품서비스 235건 모두 통과했고 두 모듈의 `build`가 성공했다. **전체 `build`는 실패했다.** 10개 Java 모듈 1,347건 중 이 작업에서 바꾸지 않은 회원서비스의 `WithdrawalResultTest` 6건이 실패했고 오류와 생략은 없다. 같은 테스트를 단독 실행하면 통과하기도 하고 실패하기도 한다. 테스트가 DB 컨테이너 시각으로 재시도 시각을 정하고 서비스는 호스트 시각으로 비교해서, 두 시계의 차이가 원인이다. 이후 두 시계가 1초 안팎으로 어긋나는 것을 재고, 테스트의 재시도 시각을 5초 앞당기면 통과하는 것을 확인했다.
