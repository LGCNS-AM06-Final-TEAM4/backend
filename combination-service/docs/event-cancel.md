# CMB-007 취소

공용 저장소의 transition은 작업 ID, 소유자, 현재 RUNNING 조건을 단일 UPDATE로 검사하고
변경 행이 한 건일 때만 True를 반환한다. DELETE는 성공 시 CANCELED를 커밋한다.
#129 워커는 publish_if_running을 트랜잭션 안에서 호출한다. 같은 조건으로 SUCCEEDED를
선점한 경우에만 persist(session)에서 결과, resultId와 필요한 발행 기록을 저장한다.
예외는 트랜잭션 밖으로 전파해 상태까지 롤백한다. 실패 처리 및 단계 변경도 RUNNING
조건을 지켜야 한다. 외부 전송은 커밋 이후에만 수행한다.
