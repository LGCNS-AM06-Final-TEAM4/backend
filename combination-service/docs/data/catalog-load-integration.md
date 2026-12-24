# #172 실제 적재 검증 실행 어댑터

브랜치: feat/2.1.9-catalog-load-integration-verification.
#171의 배치 계약/준비 코드를 복사하지 않고 병합 이후 재사용한다. 버킷 읽기 점검은 독립적으로 가능하다.
실제 검증에는 AWS 인증, 준비된 로컬 배치, Catalog 내부 주소와 Catalog 담당자의 집계 증거가 필요하다.
단위 테스트는 SDK·HTTP 모의 클라이언트이며 실제 적재 완료를 뜻하지 않는다.

## 코드와 경계

- `catalog_integration.check_bucket`: Versioning 및 네 가지 Public Access Block을 읽기 점검.
- `upload_prepared_batch`: #171 업로드 계획으로 조건부 PUT 후 실제 S3 객체를 내려받아 전체 SHA-256/크기 확인.
- `verify_s3_receipt`: 증빙의 정확한 VersionId로 GET하여 재검증. PUT·LIST·삭제·설정 변경 없음.
- `capture_candidates`: CAT-I02만 GET. 키는 환경변수에서 공급하고 리다이렉트 거부·응답 크기 제한 적용.
- CLI가 #171의 `upload_receipt_evidence`, `reconcile_load`, `verify_candidate`를 재사용한다.

새 AWS SDK는 requirements-integration.txt로 분리했다. API 이미지의 기본 의존성은 바꾸지 않는다.
AWS SDK는 역할/SSO/profile 등 표준 provider chain을 사용한다. 키·토큰을 CLI 인자나 Git 코드에 넣지 않는다.
Catalog 키는 실행 프로세스의 INTERNAL_API_KEY에서만 읽는다. .env를 통째로 로딩/출력하지 않는다.

## 선행 상태 확인

```powershell
.\combination-service\.venv\Scripts\python.exe -m pip install -r combination-service/requirements-integration.txt
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py
```

PR171_NOT_READY 또는 WAITING_FOR_PR171이면 실제 업로드·후보 호출을 시작하지 않는다.
#171 리뷰·머지 후 팀의 일반 절차로 최신 develop을 반영하고 다시 검증한다. 이 도구는 브랜치를 병합하지 않는다.
준비 상태가 READY_FOR_CONFIGURATION여도 실제 AWS 권한/배치/서비스 연결 완료를 뜻하지 않는다.

## 버킷 읽기 점검

인프라가 제공한 버킷·리전·예상 소유 계정 ID를 사용한다. 버킷 이름으로 실제 소유자를 인증할 수는 없다.
ExpectedBucketOwner를 모든 요청에 명시하여 계정이 다르면 요청이 거부되도록 한다.
일반 버킷의 Versioning Enabled와 Public Access Block 네 설정이 모두 true여야 업로드한다.
CloudFront가 catalog/*를 읽을 수 없는지까지 이 점검이 보장하지는 않는다. 인프라에서 prefix 정책을 별도 확인한다.

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py `
  --operation bucket-check --bucket APP_BUCKET --region AWS_REGION --expected-owner AWS_ACCOUNT_ID
```

현재 실행 환경에 인증이 없다면 AWS_CREDENTIALS_NOT_AVAILABLE로 중단한다.
인프라가 제공한 실행 역할이나 사용자 컴퓨터의 승인된 SSO/profile 환경에서 실행한다.
키를 채팅으로 전달하거나 .env 값을 출력해서 해결하지 않는다.
필요한 읽기 권한은 GetBucketVersioning, GetBucketPublicAccessBlock 및 객체 검증의 GetObject/GetObjectVersion이다.
업로드에는 지정 prefix의 PutObject가 추가로 필요하다. Delete·ACL 변경·버킷 생성·정책 변경은 하지 않는다.

## 업로드와 증빙

#171 도구로 준비한 **저장소 밖** 배치 폴더를 사용한다. 실제 업로드는 명시적 플래그와 증빙 출력 경로가 필요하다.

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py `
  --operation upload --package C:/PRIVATE_BATCHES/batch-001 `
  --region AWS_REGION --expected-owner AWS_ACCOUNT_ID `
  --execute-upload --output C:/PRIVATE_REPORTS/upload-run-001.json
```

인자에 --bucket을 중복 지정하지 않고 검증된 manifest의 버킷을 사용한다.
파일별 IfNoneMatch=*와 명시적 체크섬/AES256을 사용하고 manifest를 마지막에 전송한다.
같은 key가 이미 있으면 최신 VersionId를 확인하고 **해당 버전 본문을 재해시**한다.
바이트가 일치할 때만 기존 업로드를 재사용한다. 다르면 덮어쓰지 않고 중단한다.
409 조건 경합은 최대 세 번, 그 밖의 오류는 중단한다. manifest 앞 단계 실패 시 manifest를 게시하지 않는다.
읽은 S3 VersionId·전체 SHA-256·크기로 #171 증빙을 생성한다. ETag를 해시로 대신 사용하지 않는다.
증빙 저장 실패나 응답 유실 시 원격 객체를 삭제하지 않고 새 증빙 출력 경로로 같은 배치를 재실행한다.

결과 파일에는 receipt와 batchEvidence가 들어 있다. 비공개 데이터와 함께 저장소 밖에 보관한다.
다른 서비스의 DB를 직접 읽거나 쓰지 않는다. Catalog importer·활성화는 담당 서비스의 작업이다.

## 업로드 재검사와 DB 건수 대조

위 결과의 receipt 객체만 별도 JSON으로 추출해 입력한다.
Catalog 담당자는 #171 계약의 BATCH_PRODUCT_ROWS 집계를 로컬 JSON으로 제공한다.
batchId/sourceSha256/catalogVersion/productRows/differenceReasons가 필요하다.
DB 전체 COUNT나 성공 SQL 문장 수를 상품 행 수로 바꿔 넣지 않는다.

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py `
  --operation verify-s3 --package C:/PRIVATE_BATCHES/batch-001 `
  --receipt C:/PRIVATE_REPORTS/receipt.json --region AWS_REGION --expected-owner AWS_ACCOUNT_ID `
  --catalog-db-evidence C:/PRIVATE_REPORTS/catalog-db-batch.json `
  --output C:/PRIVATE_REPORTS/reconciliation-run-001.json
```

실제 S3 GET 검증 여부는 바깥 remoteAccessPerformed=true에 기록한다.
기존 reconciliation.remoteAccessPerformed=false는 대조 함수 자체가 파일 증거만 비교한다는 뜻이다.
DB 집계는 Catalog가 제공한 값이며 이 도구가 DB 실측을 했다는 뜻이 아니다.
Catalog 집계가 없으면 전체 적재 대조 완료로 보고하지 않는다.

## CAT-I02 실서버 검증

인증된 내부 네트워크에서 실행한다. gateway가 /internal을 차단하므로 gateway URL을 사용하지 않는다.
업무 서비스 포트를 새로 외부 공개하지 않고, 서비스 DNS/허용된 내부 주소를 사용한다.
HTTP는 localhost/catalog-service/*.internal만 허용한다. 다른 승인된 주소는 HTTPS를 사용한다.
자격 정보가 붙은 URL, query/fragment/path가 붙은 base URL은 거부한다.

probe-input JSON에는 queryIngredient, semanticId, calculationInput(#128 형식)이 필요하다.
대표 재료 한 줄, 고정 catalogVersion, 확정 인원·필요량을 제공한다. 포장/SKU를 임의 생성하지 않는다.
원형 상품 ID 목록은 같은 준비 배치의 curated/products.jsonl에서 직접 가져온다.
원본 API body·상품명·가격·인증 헤더는 출력/증빙에 저장하지 않고 #171의 검수 결과만 남긴다.

```powershell
# INTERNAL_API_KEY는 승인된 런타임 설정으로 공급. 값을 이 문서나 채팅에 붙이지 않는다.
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py `
  --operation probe --package C:/PRIVATE_BATCHES/batch-001 `
  --catalog-base-url http://catalog-service:8082 `
  --probe-input C:/PRIVATE_REPORTS/representative-probe.json `
  --output C:/PRIVATE_REPORTS/candidate-run-001.json
```

503 데이터 미준비와 200 빈 후보는 구분한다. redirect를 따라 내부 키를 다른 호스트에 전달하지 않는다.
포장 정보가 없으면 #128 계산이 PARTIAL로 남는다. SKU/용량 공급처 확인은 openContracts로 계속 추적한다.

## 종료 코드와 완료 보고

- 0: 선택한 동작 완료. 버킷 점검 또는 업로드 하나의 성공이 #172 전체 완료는 아니다.
- 1: 선행 PR/버킷 상태/데이터 준비/건수 대조가 아직 미완료.
- 2: 인증·입력·전송·검증 실패. 오류 코드만 출력하고 원본/키/SDK 오류문은 출력하지 않는다.

#172 완료에는 같은 배치의 실제 S3 증빙, Catalog DB 집계, 실제 후보 조회와 포장/SKU 미확인 기록이 모두 필요하다.
모의 테스트와 선행 조건 점검만으로 이슈를 종료하거나 실제 적재 완료라고 보고하지 않는다.

2026-12-23 검증: 이 브랜치 기준 Python 3.11.18 전체 테스트 155개·하위 검증 138건 통과
(새 SDK/HTTP 모의 사례 32개 포함), Node 테스트 7개 통과.
Boto3 1.45.6을 별도 검증 환경에 설치하고 사용한 S3 인자를 서비스 모델로 오프라인 확인했다.
#171이 아직 미병합이므로 실제 배치 준비 코드까지 이어지는 통합 검증은 병합 후 다시 실행해야 한다.
