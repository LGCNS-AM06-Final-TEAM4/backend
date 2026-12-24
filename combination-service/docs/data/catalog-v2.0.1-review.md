# v2.0.1 ZIP 기준 PR #171 재검수

기준: 비공개 `dy-department-json-v2.0.1.zip`, 데이터셋 v2.0.1,
속성 사전 integrated-numeric-v1.1.0, 정책 project-initial-stock-eligibility-v1.
원본 상품·ZIP·상세 상품 검증 결과는 저장소에 포함하지 않는다.

## 정책과 기대 건수

초기 재고가 0이면 is_sold_out=true, 양수이면 false다. 원천 recommendable은 그대로 두고,
재고·양수 가격·필수 데이터 검증을 통과하고 원천 recommendable이 false가 아닌 상품에
project_candidate_eligible=true를 기록한 공유본이다. 원본 판매 상태는 ZIP의 별도 이력에 있다.
이는 프로젝트 후보 정책이며 원천 추천 승인·개인별 알레르기 안전성·실제 판매 재고 인증이 아니다.

| 항목 | 기대 건수 |
| --- | ---: |
| 원천 / 적재 가능 | 14,431 / 14,431 |
| 적재 오류 | 0 |
| 추천 후보 | 13,333 |
| 추천 제외 | 1,098 |
| 원천 추천 false로 제외 | 417 |
| 품절로 제외 | 681 |
| 숫자 속성 사전 | 11,640 |

기존 후보 함수는 원천 null과 프로젝트 승인을 함께 지원하므로 로직을 바꾸지 않는다.
새 회귀 사례로 null+프로젝트 승인, 원천 false, 품절, 미승인 null을 구분하고 curated의 원형 보존을 확인한다.
속성 사전은 두 CLI의 --attribute-dictionary 입력을 통해 배치 raw와 해시·건수·증빙에 연결한다.

## ZIP부터 로컬 배치까지 재현

저장소 루트에서 Python 3.11 가상환경으로 실행한다. 테스트는 ZIP을 임시 디렉터리에 풀어
소스 manifest의 전체 파일 해시·크기를 확인하고 validate_catalog.py → prepare_catalog_s3_batch.py →
--verify-package를 실제 실행한다. 입력·curated 바이트 보존과 속성 사전 포함도 확인하고 임시 파일은 정리한다.
ZIP 경로를 제공하지 않으면 이 비공개 통합 테스트만 건너뛴다. CI에는 원본을 올리지 않는다.

```powershell
$env:CATALOG_RELEASE_ZIP = 'C:/finalPJ_date/dy-department-json-v2.0.1.zip'
Push-Location combination-service
try {
  .\.venv\Scripts\python.exe -m pytest tests/test_catalog_release_integration.py -v
} finally {
  Pop-Location
  Remove-Item Env:CATALOG_RELEASE_ZIP
}
```

실제 업로드용 실행 예시는 [배치 계약](s3-catalog-batch-contract.md)을 따른다.
테스트는 local-verification-only라는 가상 버킷 라벨만 사용하며 AWS에 접근하지 않는다.

## 리뷰 및 후속 이슈

- #151 / PR #171: 속성 사전 보존·누락 증빙 거부·입력 변조 거부, 새 버전 예시와 후보 정책 회귀 검증.
- #172: 실제 S3 증빙·DB 집계·CAT-I02 응답을 같은 배치로 대조. importer의 프로젝트 후보 반영과 초기 재고 재적재 보호 확인.
- 소스 recommendable=true만 필터링하는 importer/API는 프로젝트 후보를 누락하므로 별도 수정이 필요하다.
- 후보 총수는 특정 재료의 CAT-I02 응답 수가 아니다. 검수된 상품–재료 연결·semanticId·버전·포장 조건은 별도 검증한다.
- 공유 ZIP의 규칙·원천 이력은 배치 CLI 업로드 대상에 자동 포함되지 않는다. 원본 ZIP과 해시를 비공개 작업 이력에 보관한다.

## 실행 결과 (2026-12-23)

- Python 3.11.9, pytest 9.2.0. CATALOG_RELEASE_ZIP에 공유 ZIP 경로를 제공했다.
- 관련 테스트 40개·하위 검증 22건 통과. 실제 ZIP의 13개 파일 무결성, 위 기대 건수,
  두 CLI 및 준비 파일 재검증·원형 보존을 확인했다.
- 전체 pytest 185개·하위 검증 138건 통과. 기본 pytest 임시 폴더 접근 오류는
  `--basetemp`에 새 임시 경로를 지정해 해결한 뒤 전체를 다시 실행했다.
- 변경 Python 6개 파일 Ruff 검사와 git diff --check 통과.
- 로컬 계획은 PREPARED_NOT_UPLOADED / activationAllowed=false / remoteAccessPerformed=false.
- AWS 업로드·Catalog DB 적재·실제 CAT-I02 호출은 미실행. Java/Node 코드는 변경하지 않았다.

로컬 준비 성공을 S3·DB 적재 완료로 처리하지 않는다.
