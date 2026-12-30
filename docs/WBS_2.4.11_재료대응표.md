# WBS 2.4.11 · 재료 대응표 판정

승인한 대응표 파일로 못 먹는 재료 제약의 유효 ID를 판정하는 `com.yorijori.preference.ingredient.IngredientMapping`을 설명한다. DB, Spring, 시계를 쓰지 않는 순수 코드다. 테스트는 합성 데이터만 쓴다. 저장, 추천판 전환, 홈과 PREF-I01 연결은 [안전 제약 재매핑](WBS_2.4.11_안전제약재매핑.md)에 있다.

## 파일

UTF-8 JSON 하나에 원천판과 대상판 한 쌍을 담는다. 아래 해시와 재료는 형식 예시다.

```json
{
  "schemaVersion": "ingredient-mapping-1",
  "mappingVersion": "synthetic-1",
  "status": "APPROVED",
  "source": {"releaseVersion": "ingredient-<sha256 64자>", "activeIds": ["SEM-OLD"]},
  "target": {"releaseVersion": "ingredient-<sha256 64자>", "activeIds": ["SEM-NEW"]},
  "entries": [
    {"sourceId": "SEM-OLD", "targetIds": ["SEM-NEW"], "relation": "SAME_MEANING", "evidence": "의미가 같다고 본 근거",
     "reviews": [
       {"reviewer": "검수자A", "decision": "APPROVED", "reviewedAt": "2026-12-29T00:00:00Z"},
       {"reviewer": "검수자B", "decision": "APPROVED", "reviewedAt": "2026-12-29T01:00:00Z"}
     ]}
  ]
}
```

- `releaseVersion`은 [상품서비스 적재 기록](WBS_2.4.11_재료사전적재.md)의 `ingredient-{파일 SHA-256}`이다. `activeIds`는 그 파일에서 승인한 재료 전체다.
- `relation`별 `targetIds` 개수는 `SAME_MEANING` 1, `MERGE` 1, `SPLIT` 2 이상, `MEANING_CHANGED` 0 이상, `REMOVED` 0이다. 옮기지 않는 관계의 `targetIds`는 재확인 화면에 쓸 후보일 뿐이다.
- ID가 그대로여도 `SAME_MEANING` 행이 필요하다. 행이 없으면 누락으로 본다.
- 둘 이상이 같은 대상 ID로 가면 그 행을 모두 `MERGE`로 적는다. ID를 유지하는 행도 같다.

## 파일 오류와 사용자 미해결

| 구분 | 경우 | 결과 |
| --- | --- | --- |
| 판 전체 오류 | 승인 해시 불일치, 읽기 실패, 모르는 필드, `APPROVED`가 아님, 두 판이 같음, 활성이 아닌 ID, ID 중복, 같은 원천 ID가 두 번 나옴, 표시하지 않은 병합, 검수자 중복, 수신한 추천판과 대상판 불일치 | `ValidationFailure`. 전환하지 않는다 |
| 사용자 미해결 | `SPLIT`, `MEANING_CHANGED`, `REMOVED`, `MAPPING_MISSING`, `NOT_CROSS_APPROVED`(승인 2명 미만), `REVIEW_REJECTED`, `ORIGIN_UNKNOWN`, `SOURCE_RELEASE_MISMATCH`, `SOURCE_ID_INACTIVE`, `TARGET_ID_INACTIVE`, `EVIDENCE_CONFLICT`, `REVERSE_APPROVAL_REQUIRED` | 그 사용자만 `ready() == false` |

미해결이 하나라도 있으면 `confirmedIds()`와 `temporaryIds()`가 예외를 던진다. 일부 재료만 적용한 채 추천하는 것을 막기 위해서다.

## 호출 순서

실행되는 예시는 `IngredientMappingTest.integrationExample()`이다.

```java
var mapping = IngredientMapping.load(path, approvedSha256);
mapping.verifyTarget(manifestIngredientReleaseVersion, ingredientIdsInRelease);
var result = mapping.judge(List.of(new Constraint(
        constraintId, State.DIRECT, new Ref(registeredReleaseOrNull, targetId), currentAppliedOrNull)));
if (result.ready()) {
    result.confirmedIds();  // DIRECT, CONFIRMED
    result.temporaryIds();  // PENDING, STAGED_SAFETY. 이것도 즉시 제외한다
}
```

`Decision.outcome()`이 `APPLY`면 `applied()`를 저장하고, `UNCHANGED`면 쓰지 않는다. `constraint()`는 받은 원본 그대로다. `blockedSourceIds()`는 전환 전 영향 조사에 쓴다.

부르는 쪽이 지킬 것:

- 탈퇴 처리 중이거나 끝난 사용자(`BLOCKED`, `LOCAL_DONE`), 해제·취소된 제약, Reset 이전 세대의 스와이프 제약, 알레르기, 상품 자체 제외는 넘기지 않는다. 연결 행동이 끊긴 활성 제약은 빼지 말고 판을 `null`로 넘긴다.
- 등록 당시 재료판은 확인된 근거가 있을 때만 넣는다. 속성 사전 버전은 재료판이 아니다.
- 한 사용자의 제약을 모두 모아 한 번에 넘긴다.
- 추천판과 대응표의 철회 여부는 부르는 쪽이 확인한다. 엔진은 철회를 알 수 없다.
- 미해결을 상품 소진으로 처리하지 않는다. 홈은 공급을 멈추고 PREF-I01은 503 `CONTEXT_NOT_READY`를 준다. 일반 검색과 알레르기 정보는 막지 않는다.

## 반복, 연속 전환, 복구

- **반복**: 같은 대상판에 다시 적용하면 처음 근거로 다시 계산해 결과가 같을 때만 `UNCHANGED`다. 누락을 채운 개정 파일을 써도 이미 옮긴 제약은 첫 기록을 유지한다. 결과가 달라지면 덮어쓰지 않고 `EVIDENCE_CONFLICT`로 남긴다.
- **연속 전환**: d1→d2 다음의 d2→d3은 현재 적용 기록(d2)에서 시작한다. d2에서 미해결이던 d1 제약은 d2→d3 파일로 풀리지 않는다. d1→d3 파일이나 재확인이 필요하다.
- **이전 판 복구**: 정방향 파일의 `rollback(constraints, reverse)`를 쓴다. 원천판에서 쓰던 ID가 남아 있으면 그 ID로 돌아가므로 병합한 재료도 원래대로 나뉜다. 대상판에서 새로 등록한 제약은 따로 승인한 역방향 파일이 있을 때만 옮긴다. 정방향 표를 뒤집어 추정하지 않는다.
- **사용자 재확인**: 새 판에서 다시 등록한 제약은 대응표 없이 유효하다. 기존 미해결 제약은 사용자가 확인한 뒤 통합 코드가 비활성으로 바꿔야 한다. 그대로 두면 계속 미해결이다.

## 통합할 때 바꾼 것

로컬 코드에는 반영했고 공용 API와 ERD 원본은 바꾸지 않았다. 반영하려면 별도 승인이 필요하다.

| 대상 | 전 | 후 |
| --- | --- | --- |
| CAT-I05 manifest | 재료판 정보 없음 | 선택 문자열 `ingredientReleaseVersion`. 유효한 판이 없거나 철회·불일치면 생략한다. 생략되면 재료 제약이 안전하다고 추정하지 않는다 |
| `catalog_replica_state` | 속성 사전 버전만 있음 | 적용한 재료판(NULL 허용) |
| 적용 기록 | 없음 | `user_constraint`를 고치지 않는 새 표. 제약마다 현재 결과 한 행이고 값은 `Applied`의 원천판·원천 ID·대상 ID·근거 |

1. 배포: 취향서비스 마이그레이션(추가만) → 새 필드가 없어도 동작하는 취향서비스 → 상품서비스의 manifest 필드 → 승인 파일 설정.
2. 전환: 추천판 적용과 같은 트랜잭션에서 제약을 다시 읽어 판정하고 적용 기록, 추천판, 사용자 버전, 준비 카드 무효화를 함께 저장한다. 실패하면 모두 되돌린다.
3. 복구: 이전 추천판이 철회되지 않았을 때만 `rollback` 결과와 함께 되돌린다. 철회됐으면 공급을 막는다. 추가한 열과 표는 이전 코드가 읽지 않으므로 남겨 둔다.

## 운영 전 조건과 한계

- 승인된 재료사전과 대응표가 아직 없다. 미승인 재료 후보 474종은 쓰지 않는다.
- 엔진은 `activeIds`가 실제 재료사전 파일과 같은지 직접 확인하지 못한다. 승인할 때 두 재료사전 파일과 대조해야 한다. 대상판은 `verifyTarget`이 추천판에 나온 ID가 빠졌는지만 확인한다.
- 검수자 이름이 실제로 다른 사람인지도 승인 절차에서 확인한다. 엔진은 이름이 다른지만 본다.
- 처음 재료판을 적용할 때 등록 판을 모르는 기존 직접 등록 제약은 `ORIGIN_UNKNOWN`이다. 근거를 확인하거나 사용자가 재확인해야 한다.

## 확인

`./gradlew :preference-service:test --tests "*IngredientMappingTest"` (Docker 불필요)
