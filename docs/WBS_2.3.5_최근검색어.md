# WBS 2.3.5 최근 검색어

[이슈 #150](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/150) · [공유 API CAT-005·006](https://docs.google.com/spreadsheets/d/1PzDCuFHrJMQ6IqohCPUP1nCrcR9A770H-FD7hA2IAOo/edit#gid=103&range=A10:J11)

1. `GET /api/v1/products/search/recent-keywords`로 본인의 활성 검색어를 최신순 최대 10개까지 조회한다. 빈 목록에도 강한 ETag가 있다. 응답은 개인 캐시에 저장하지 않는다.
2. 명시적인 첫 페이지 검색(CAT-003)에 해당 ETag를 `Recent-Search-Version`으로 보내고 새 `Search-Request-Id`를 함께 보낸다. 검색 후 목록과 ETag를 다시 조회한다.
3. `DELETE /api/v1/products/search/recent-keywords?keyword=...`에 조회한 ETag를 따옴표까지 포함해 `If-Match`로 보내고 새 UUID를 `Idempotency-Key`로 보낸다. 성공하면 목록을 다시 조회한다.

기존 2-A 초안의 204와 SEARCH_HISTORY_CHANGED는 공유 API의 200(data=null)과 VERSION_CONFLICT로 변경됐다. 삭제는 기존 V3의 deleted_at을 사용한다. 사용자 상태 행을 잠그고 삭제·revision 증가·결과 저장을 함께 커밋한다. 검색어를 다시 기록하면 기존 행이 활성화된다.

| 응답 | 클라이언트 처리 |
| --- | --- |
| 409 VERSION_CONFLICT | 다시 조회하고 사용자 확인 후 새 키로 요청한다. |
| 409 COMMAND_IN_PROGRESS, 503 SAVE_RESULT_UNKNOWN, 응답 유실 | 같은 키·검색어·If-Match로 재시도한다. |
| 422 COMMAND_PAYLOAD_MISMATCH | 같은 키로 다른 조건을 보내지 않았는지 확인한다. |
| 403 ACCOUNT_BLOCKED, 503 SEARCH_HISTORY_NOT_READY | 빈 이력으로 취급하지 않는다. |

활성 계정에서 완료된 요청은 현재 버전을 비교하기 전에 최초 결과(성공·404·버전 충돌)를 반환한다. 같은 키와 태그에서 NFKC·공백·대소문자 정규화 결과가 같으면 동일한 삭제로 본다. 검색 기록과 삭제의 명령 키는 사용자·계정 수명별로 공유한다.

## 검증

Java 17과 Docker에서 `./gradlew.bat :catalog-service:test --tests "*ProductSearchPostgresTest"`를 실행한다. MockMvc와 PostgreSQL 18로 조회부터 기록·삭제·재검색·재시도까지 확인한다. 별도 연결로 사용자 행을 잠가 충돌을 재현하고 테스트 DB의 결과 저장을 강제로 실패시켜 롤백을 확인한다. 실제 Gateway와 프런트엔드 연동은 이 테스트에 포함되지 않는다.
