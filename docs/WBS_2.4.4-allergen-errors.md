# WBS 2.4.4 알레르기 조회 오류 응답 수정

[취향 프로필](WBS_2.4.4_취향프로필.md) · [PR #162](https://github.com/LGCNS-AM06-Final-TEAM4/backend/pull/162) · [이슈 #161](https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/161)

PREF-I03 `GET /internal/v1/users/{userId}/allergens`의 오류 응답 두 가지를 고쳤다. API 필드와 DB 구조는 바꾸지 않았다. 이번 수정용 GitHub 이슈 번호는 아직 확인하지 못했다.

## 고친 문제

| 상황 | 수정 전 | 수정 후 |
|---|---|---|
| 취향 행이 없는 온보딩 전 회원 | 404 USER_NOT_FOUND | 503 SAFETY_CONTEXT_NOT_READY |
| DB 조회 실패, DB 연결 실패 | 500 INTERNAL_ERROR | 503 SAFETY_CONTEXT_NOT_READY |

취향 행은 가입할 때가 아니라 온보딩 저장 등의 시점에 생긴다. 그래서 같은 미응답 회원이 행 유무에 따라 404와 503으로 갈렸다. PR #162와 이슈 #161은 미응답을 503으로 적었다.

## 그대로인 동작

| 상황 | 응답 |
|---|---|
| 알레르기 "없음"을 직접 선택 | 200, 빈 배열 |
| 표준 코드로 확인된 알레르기 | 200, `allergenCodes`와 `dictionaryVersion`, `constraintVersion` |
| 행이 있는 미응답, 미매핑 직접 입력, 사전 판 불일치 | 503 SAFETY_CONTEXT_NOT_READY |
| 탈퇴로 차단한 계정(취향 행이 없어도 같음) | 404 USER_NOT_FOUND |
| 내부 키 없음 | 401 |

PREF-I04(온보딩 완료 여부)와 PREF-004·005(마이 취향)의 코드는 바꾸지 않았다.

## 결정과 이유

- **DB 장애도 `SAFETY_CONTEXT_NOT_READY`를 쓴다.** 호출자에게는 둘 다 "알레르기를 확인하지 못함"이고 기존 메시지와 뜻이 맞는다. `PROFILE_READ_UNAVAILABLE`의 메시지는 온보딩 완료 여부에 대한 것이라 쓰지 않았다. 새 코드는 만들지 않았다.
- **예외는 컨트롤러에서 바꾼다.** DB에 연결하지 못하면 트랜잭션이 시작되기 전에 실패하므로 `@Transactional` 메서드 안에서는 잡을 수 없다.
- **원인 예외를 넘기지 않는다.** SQL과 사용자 값이 응답이나 공통 오류 로그에 남지 않게 한다. PREF-I04와 같은 방식이다.
- **Identity에 계정을 되묻지 않는다.** 그래서 가입한 적 없는 ID도 온보딩 전 회원과 구별하지 못하고 503이다.

## 검증

2027-01-02, Java 17, Docker 사용. 시험은 매번 새로 띄우는 PostgreSQL 18 컨테이너를 쓴다.

- **수정 전**: `AllergenErrorsPostgresTest`에서 행 없는 회원 1건이 404, 테이블 조회 실패 3건과 연결 실패 1건이 500으로 실패했다. 이때 미매핑 시험 1건도 실패했는데, 시험 데이터가 DB CHECK를 어긴 것이어서 시험을 고쳤다.
- **수정 후**: 같은 시험 13건 통과.
- `gradlew.bat :preference-service:build --max-workers=2` 성공. 507건에서 실패·오류·생략 0건.
- `gradlew.bat build --max-workers=2` 성공. XML 기준 Java 전체 1,610건에서 실패·오류·생략 0건. preference-service 시험은 바로 앞 모듈 빌드의 결과를 재사용했다(UP-TO-DATE).

기존 `ProfilePostgresTest`는 행 없는 회원을 404로 고정하고 있어 503으로 고쳤다.

## 한계와 통합할 때 볼 것

- 실제 Gateway·Catalog와 연결해 확인하지는 않았다. 코드로 보면 Catalog의 `PreferenceSearchSafetyClient`는 이 API의 모든 오류를 503 SAFETY_CONTEXT_NOT_READY로 바꾸므로 검색 응답은 달라지지 않는다.
- 원인 예외를 남기지 않아 로그만으로는 미응답과 DB 장애를 구별하기 어렵다. DB 장애는 상태 확인과 연결 풀 로그로 본다.
- 온보딩 전 회원 조회도 이제 5xx라 호출마다 ERROR 로그가 남고 5xx 지표에 잡힌다.
- 공유 API 명세는 바꾸지 않았다.
- `ProfileController`, `ProfileService`, `ProfilePostgresTest`를 함께 고치는 다른 브랜치와 합칠 때 충돌할 수 있다.
