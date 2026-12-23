Closes #

## 대상 서비스 모듈
<!-- identity / catalog / preference / combination / order / community / core/common / infra -->

## 무엇을 바꿨나요


## 확인한 방법
<!-- 실행한 명령어, API 요청/응답 예시 등 -->

## 체크리스트
- [ ] Java 17 환경에서 `./gradlew build` 통과 확인
- [ ] DB 스키마 변경 시 Flyway 마이그레이션 파일(`V{번호}__설명.sql`) 작성 완료 (해당 시)
- [ ] 민감 정보(비밀번호, API 키, JWT 시크릿 등)가 코드/설정에 포함되지 않았음 확인
- [ ] 새 서비스 간 동기 호출(OpenFeign) 추가 시 인프라 담당자와 사전 협의 완료 (해당 시)

## 리뷰어가 봐 주셨으면 하는 부분
