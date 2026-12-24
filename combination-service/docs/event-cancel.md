# CMB-007 취소

`DELETE /api/v1/ai-shopping/jobs/{jobId}`는 취소 성공 시 본문 없이 HTTP 204를 반환한다. 이미 끝난 작업은 409 JOB_ALREADY_FINISHED를 반환한다.

기본 EventRuntime은 카드 작업만 처리한다. #240의 조합 생성 작업은 별도 저장소를 사용하므로 취소 연동이 남아 있다.

저장소의 transition은 작업 ID, 소유자, 현재 RUNNING 조건을 단일 UPDATE로 검사하고
변경 행이 한 건일 때만 True를 반환한다. DELETE는 성공 시 CANCELED를 커밋한다.
공용 워커 연동 시 publish_if_running 또는 동등한 조건부 갱신을 트랜잭션 안에서 사용해야 한다. 같은 조건으로 SUCCEEDED를
선점한 경우에만 persist(session)에서 결과, resultId와 필요한 발행 기록을 저장한다.
예외는 트랜잭션 밖으로 전파해 상태까지 롤백한다. 실패 처리 및 단계 변경도 RUNNING
조건을 지켜야 한다. 외부 전송은 커밋 이후에만 수행한다.
