# WBS 2.4.5 스와이프 Pending·확정·Undo와 싫어요 사유 처리

[공유 API 명세 preference-service](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=102) 19~21, 41행 기준이다. 네 API 모두 POST이며 Gateway의 X-User-Id와 JSON 본문을 사용한다.

| API | /api/v1/home 하위 경로 | 동작 |
| --- | --- | --- |
| PREF-016 | /swipes | LEFT·RIGHT·UP을 각각 TASTE_DISLIKE·LIKE·SKIP으로 저장한다. |
| PREF-017 | /swipes/undo | 직전 GESTURE Pending만 취소하고 새 토큰으로 원래 카드를 복원한다. |
| PREF-018 | /dislike-feedbacks | 비싸요는 PRICE_DISLIKE, 그냥 별로예요는 GENERAL_MODAL, 못 먹어요는 CANNOT_EAT로 기록한다. 202를 반환한다. |
| PREF-027 | /sessions/current/advance | 기존 안전 접수 ID를 Pending으로 승격한다. |

## 요청과 복구

PREF-016 요청 예시다. 실제 값은 PREF-011·012와 직전 성공 응답에서 받는다.

```json
{
  "commandId": "d24399a8-9209-4de5-b2b1-09ff4baeb2eb",
  "sessionId": "s1",
  "scopeGeneration": "0",
  "epoch": "0",
  "expectedAuthorityRevision": "17",
  "productId": "p1",
  "cardToken": "issued-token",
  "direction": "RIGHT"
}
```

- 같은 사용자·명령의 동시 처리는 409 COMMAND_IN_PROGRESS다. 커밋 후 같은 명령·본문은 기존 응답을 반환한다. 다른 본문은 422다. 탈퇴 또는 초기화 이전 응답은 재생하지 않는다. 503 SAVE_RESULT_UNKNOWN이면 명령 ID와 본문을 유지한다.
- 사용자 행, 세션, 슬롯 순으로 잠근다. 정상 전환마다 직전 Pending에만 event_ord와 committed_at을 부여한다. 확정 LIKE 10건에서 해금한다. 사용자 판·변경 저널·응답 기록을 함께 커밋한다. 채널별 집계와 추천 재계산은 후속 WBS에서 처리한다.
- CANNOT_EAT는 semanticIds 생략 또는 빈 배열이면 상품만 제외한다. 선택한 ID는 서버가 배정한 카드와 최초 노출 당시 검증한 재료 목록에 있어야 한다. SWIPE 제약 및 EVT-003을 저장하고 준비 슬롯을 재검사한다. 다음 카드가 없으면 기존 Pending과 STAGED_SAFETY가 공존한다. PREF-012로 복구한 뒤 별도 commandId와 기존 safetyActionId로 PREF-027을 호출한다.

## 노출 후 품절·추천 중단·Catalog 교체

- 최초 노출 시 PREF-026은 SwipeRepository.exposureEvidence(product, catalog) 결과를 delivery_context.firstExposure에 병합한다. catalogVersion, dictionaryVersion, attributeIds, priceKrw, departmentId, productTypeId, ingredientIds, safetyMetadataVersion을 원노출과 함께 보존한다. 노출 전 판매·안전 검증은 별도로 필요하다. 재개·복귀 때 이 값을 갱신하지 않는다.
- PREF-016·018은 이미 노출된 상품의 행동을 위 근거로 저장한다. 현재 상품의 판매 상태가 바뀌어도 입력은 유효하다. 다음 카드, Undo 복원 대상, Undo 이후 재개 대상은 모두 적용 중인 Catalog 판과 판매·안전 조건을 통과해야 한다.
- 최초 노출 근거가 빈 객체인 초기 슬롯은 같은 상품판의 근거로 보완한다. 상품판만 바뀌었고 기존 추천판의 사전이 남아 있다면 서버에 보존된 카드의 재료·가격을 사용한다. 이때 확인할 수 없는 속성은 빈 배열로 둔다. 기존 사전까지 사라져 원래 근거를 확인할 수 없으면 STALE_EXPOSURE를 반환한다.

## 2.4.6·2.4.13 연동 기준

- 2.4.6에서 세션을 교체하기 전에 활성 STAGED_SAFETY를 조회한다. 기존 세션에서 접수를 복구하고 PREF-027을 완료할 때까지 세션 교체를 보류한다. 새 세션으로 바꾸면 기존 접수를 새 세션에서 전환할 수 없다.
- 프론트는 새 카드의 최초 표시를 PREF-026으로 기록한 뒤 Undo를 활성화한다. 노출 수락 전 요청은 409 EXPOSURE_REQUIRED다. RESTORE 및 이미 노출된 RESUME은 다시 집계하지 않는다.

기존 V2 JSONB를 사용한다. 아래는 서버 내부 저장 규칙이다. 후속 공급·노출 경로에서도 같은 사용자 잠금과 epoch, 제약 판, 세션 세대를 확인한다.

- ACTIVE 세션의 generation은 user_preference.session_generation과 같아야 한다. navigation_state에는 writerId, currentSlotNo, nextSlotNo, resumeSlotNo를 둔다. exhausted는 실제 소진이 확인될 때만 true로 둔다. 현재 슬롯과 다음 슬롯은 같은 세대·사용자·세션의 recommendation_snapshot을 참조한다.
- delivery_context에 writerId, assignmentGeneration, frozenRole, cardToken, actualType, policyVersion, logicalPosition, presentationKind, gateEvidence, nextSlotNo를 기록한다. 승인된 표시 주체가 바뀌면 토큰도 갱신한다. card에는 PREF-011 공개 카드 필드와 ingredients를 보존한다. 복원 시 찜 상태를 다시 읽는다.
- PREF-026은 첫 표시 수락 시 EXPOSED와 exposed_at, countedExposureId, firstExposure를 함께 저장한다. CURRENT 슬롯의 유효한 원노출이 필요하다. 다음 슬롯은 FROZEN, 역할 NEXT, gateEvidence 값 READY여야 한다. 전환은 해당 슬롯을 CURRENT로 바꾸고 그 슬롯의 nextSlotNo를 다음 포인터로 사용한다. 후속 공급에서 이어지는 NEXT 배정을 보충한다. Undo는 기존 노출을 보존하고 복귀 직전 슬롯을 RESUME으로 둔다.
- 2.4.4와 같은 preference.home.approved-dictionary 및 preference.home.approved-safety-metadata 설정이 필요하다. 미설정 또는 안전 확인 실패 시 다음 카드 공급과 복원을 차단한다. 안전 접수 중에는 제외된 카드를 다시 노출하지 않고 현재 접수의 원래 슬롯 포인터를 유지한다.

## 검증

Java 17과 Docker에서 `./gradlew :preference-service:test --tests '*SwipePostgresTest'`를 실행한다. PostgreSQL 18 Testcontainers와 MockMvc로 검증한다. Docker가 없으면 skipped 수를 확인한다.

실제 Gateway 인증, Catalog 사본 적재, PREF-011·012의 카드 공급과 PREF-026의 첫 노출, 재접속·표시 권한 인계, 비동기 집계 및 이벤트 소비는 별도 통합 검증 대상이다.
