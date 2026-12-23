# 2.1.9 결정: 비공개 S3의 변경 불가 전체 배치 스냅샷

상태: 이슈 2.1.9의 기본 계약으로 채택. 경로/manifest/준비·증빙 검증을 구현했다.
실제 AWS 업로드, IAM/Terraform 변경, Catalog DB importer 및 운영 활성화는 후속 연결이다.
업로드 준비 완료를 S3 업로드 완료나 DB 적재 완료라고 보고하지 않는다.

## 결정과 이유

| 결정 | 목적과 장점 |
| --- | --- |
| 비공개 앱 버킷의 catalog 전용 prefix | 원본을 GitHub·브라우저 공개 경로에서 분리. 기존 인프라 재사용 |
| raw / curated / validation 분리 | 원본 보존, 적재 대상 구분, 오류·건수 추적과 재현 |
| 배치별 새 key와 전체 스냅샷 | 소규모 초기 데이터에서 변경분 순서·삭제 추적 복잡도를 줄이고 이전 배치 재처리 가능 |
| SHA-256, 행 수, 크기, manifest | 잘못된 버전·누락 파일·변경된 파일과 원천/적재 파일 혼동 방지 |
| 파일 먼저, manifest 마지막 게시 | 업로드 중인 파일을 완성된 배치로 잘못 발견할 가능성을 줄임 |
| If-None-Match: * | 같은 key의 실수 덮어쓰기 방지 |
| S3 보관과 DB 활성화 분리 | 업로드만으로 서비스 상품이 바뀌지 않고 검증 후 반영 가능 |
| 변경분 대신 전체 스냅샷부터 시작 | 현재 프로젝트 규모에 적절. 대규모/빈번한 변경에서 delta·CDC는 별도 설계 |

AWS는 원본·가공 계층과 접근 범위를 분리하는 데이터 레이크 패턴을 권고한다.
이 문서의 정확한 prefix와 배치 형식이 모든 리테일 회사의 공통 규격이라는 뜻은 아니다.
AWS의 계층별 버킷 분리 권고를 프로젝트의 기존 앱 버킷 1개 구조에 맞춰 prefix로 축소했다.
데이터 등급·권한·보존 요구가 달라지면 별도 데이터 버킷으로 분리할 수 있다.

근거:
- [AWS 데이터 계층·경로 설계](https://docs.aws.amazon.com/prescriptive-guidance/latest/defining-bucket-names-data-lakes/naming-structure-data-layers.html)
- [S3 조건부 쓰기로 덮어쓰기 방지](https://docs.aws.amazon.com/AmazonS3/latest/userguide/conditional-writes.html)
- [S3 체크섬 기반 무결성 확인](https://docs.aws.amazon.com/AmazonS3/latest/userguide/checking-object-integrity.html)

## 경로와 버전

```text
s3://<인프라가 제공한 앱 버킷>/catalog/<dev|stage|prod>/batches/<batchId>/
  raw/products.jsonl
  raw/attribute-dictionary.json          # --attribute-dictionary로 제공한 숫자 속성 사전
  raw/allergen-code-dictionary.json
  raw/allergen-evidence.jsonl             # 검증에 제공한 경우
  raw/recipes.jsonl                       # 검증에 제공한 경우
  raw/recipe-ingredient-links.jsonl        # 레시피 재료 링크, 상품-재료 링크로 오인하지 않음
  raw/ingredient-dictionary.json          # 재료 링크 검증에 사용한 사전
  curated/products.jsonl
  validation/summary.json
  validation/results.jsonl
  manifest.json                          # S3에서는 가장 마지막에 게시
```

- batchId: UTC `YYYYMMDDTHHMMSSZ-랜덤8자리hex`, 예: `20261223T010000Z-1234abcd`
- datasetVersion: 제공받은 원천 데이터셋의 버전. 현재 공유본: `dy-department-json-v2.0.1`
- catalogVersion: `catalog-<batchId>`. 같은 원천을 다시 처리해도 새 배치는 새 버전이다.
- S3 VersionId: S3가 객체 업로드마다 부여하는 식별자. 위의 논리 버전과 다른 값이다.
- sourceSha256: 원천 products.jsonl의 바이트 해시. curated 파일 해시와 혼용하지 않는다.
- files[].sha256/bytes/records: 각 파일 자체의 해시·크기·JSONL 행 수. JSON 사전에는 records=null.

이름과 버전은 DB 컬럼 추가를 강제하지 않는다. Catalog가 기존 catalog_version/source_revision,
적재 작업 이력과 어떻게 연결할지는 담당 importer에서 결정한다.
기본 포맷은 현재 입력과 같은 JSONL이며, 1회 PutObject 기준 파일당 5GiB 이내만 허용한다.
멀티파트/압축/Parquet·delta ingestion 도입은 별도 형식 버전으로 검토한다.

## 원본 보존과 준비 코드

`app/data_pipeline/s3_catalog_batch.py`:

1. `prepare_batch`: #103의 실제 검증 실행 결과와 입력 파일의 해시를 묶는다.
2. 원천과 검증에 사용한 참조 파일을 raw에 바이트 그대로 복사한다. 소스 파일은 변경하지 않는다.
3. loadable=true인 원천 행만 그대로 curated에 출력한다. 추천 제외를 다시 빼지 않는다.
4. 상품 ID·가격·판매 상태 null·추천 판정은 바꾸지 않는다. 중복·적재 오류 행은 raw/판정 기록에 남는다.
5. manifest와 파일 해시, 원천 행 번호→판정→curated 레코드의 일치를 다시 검사한다.
6. Git 저장소 안에는 비공개 배치를 만들지 않는다. 새 외부 디렉터리에만 준비하고 기존 배치를 덮어쓰지 않는다.

모든 입력 해시가 검증 실행 때와 같아야 하며 입력이 바뀌면 준비를 실패시킨다.
판정 결과가 없는 참조 파일을 임의로 끼워 넣지 않는다. 원천을 완전히 미러링하는 전체 스냅샷이지만
curated는 그중 적재 가능 부분집합이다. 검증 오류/미매핑/근거 미확인은 summary와 기존 리포트로 검토한다.
loadable 0건은 실수로 빈 전체 교체가 되지 않도록 준비를 거부한다.

`activationMode=EXPLICIT_AFTER_RECONCILIATION`, `deletionPolicy=NO_AUTOMATIC_DELETIONS`다.
원천에 없거나 검증에서 탈락했다는 이유로 현재 DB 상품을 자동 삭제하지 않는다.
전체 교체·미포함 상품의 비활성화는 Catalog의 별도 검토·활성화 절차가 필요하다.

## 업로드·증빙 계약

`upload_plan(directory)`는 **AWS를 호출하지 않고** 검증된 파일 목록과 순서를 반환한다.
각 파일은 If-None-Match=*, AES256, 명시적 base64 SHA-256 체크섬을 사용하도록 계획한다.
ACL·공개 읽기·비밀키를 포함하지 않는다. 전체 폴더를 재귀 sync하지 않고 manifest의 파일만 취급한다.
데이터 파일의 성공·무결성을 확인한 다음 manifest를 마지막에 올린다.
실패한 객체는 같은 바이트/체크섬인지 확인하고 재시도한다. 412 발생 시 기존 파일을 무조건 덮어쓰지 않는다.
중간 실패 시 manifest를 게시하지 않으며 재시작은 업로드된 파일의 일치 여부부터 확인한다.
S3 다중 객체 업로드가 하나의 트랜잭션이라는 뜻은 아니다. importer도 모든 참조 파일을 재검사해야 한다.

업로더는 성공 결과를 다음 형식으로 내보낸다. 아래는 일부 항목을 보여주는 형식 예시다.

```json
{
  "formatVersion":"catalog-s3-upload-receipt-v1",
  "bucket":"실제 앱 버킷 이름",
  "batchId":"20261223T010000Z-1234abcd",
  "objects":[
    {"key":"배치의 파일 key","sha256":"파일 전체의 실제 64자리 SHA-256","bytes":123,
     "versionId":"S3가 반환한 실제 VersionId","checksumType":"FULL_OBJECT"}
  ]
}
```

모든 파일과 최종 manifest의 증빙이 필요하다. ETag를 SHA-256으로 취급하지 않는다.
v1은 단일 PUT 전체 객체 체크섬을 사용하며 COMPOSITE 체크섬을 전체 해시처럼 받아들이지 않는다.
업로더가 서버 검증 결과/해당 VersionId의 본문 검증으로 실제 일치를 확인한 뒤 값을 기록해야 한다.

`upload_receipt_evidence`는 이 **내보낸 증빙만 로컬 대조**한다. 버킷·배치·key·해시·크기·VersionId가
모두 맞아야 기존 2.1.9 도구가 읽는 S3 단계 증거를 만든다. 증빙의 사실성을 실서버에 재조회한 것은 아니다.
Catalog DB 증거는 여전히 null이므로 S3 증빙만으로 전체 대조를 완료하지 않는다.
importer는 manifest/데이터의 확인된 VersionId를 작업 기록에 고정하고 실제 바이트 해시도 검증해야 한다.

## 책임과 데이터 흐름

```mermaid
flowchart LR
  A[로컬 비공개 원천] --> B[combination의 오프라인 검증·배치 준비]
  B --> C[S3 raw·curated·validation·manifest]
  C --> D[Catalog 전용 importer: 후속]
  D --> E[Catalog PostgreSQL]
  E --> F[Catalog CAT-I02]
  F --> G[combination 조합 계산]
```

| 담당 | 역할 |
| --- | --- |
| 데이터/combination 담당 | 원천 관리, 검증, 배치 준비, 적재 건수·후보·포장 정보 대조 |
| 인프라 담당 | 기존 앱 버킷과 prefix 권한, 업로더 실행 역할, 실제 업로드/무결성 확인과 증빙 |
| Catalog 담당 | manifest 소비·입력 변환·DB 적재/작업 이력·활성화·CAT-I02 공급 |
| combination 런타임 | Catalog API의 후보로 계산. 요청마다 S3 원본 전체를 읽거나 Catalog DB를 직접 조회하지 않음 |

준비 코드의 curated JSONL은 **원천 필드명을 유지한 적재 입력**이다. Catalog 테이블 스키마와 같다는 뜻이 아니다.
Catalog importer가 원형 product_id→productId와 가격/판매 상태 등의 필드 계약을 변환해야 한다.
recipe-ingredient-links만으로 Catalog의 검수된 상품–재료 관계를 만들어서는 안 된다.
표준 재료 사전의 PUBLISHED/active 및 검수 상품 연결 공급, 포장·SKU 계약은 별도로 확인한다.

DB 적용은 배치 입력 검증 → 신규/갱신/실패 집계 → 대표 재료 CAT-I02 점검 → 명시적 활성화 순서다.
S3 manifest 게시를 서비스 활성화와 연결하는 자동 트리거는 이번 변경에 없다.
현재 배치와 직전 정상 배치의 key/VersionId/manifest 해시를 운영 이력에 남겨 재적재로 복구한다.
기존 동일 key의 이전 S3 버전만 믿고 롤백하지 않는다.

## 인프라와 이미지의 경계

`infra/aws/base/s3.tf`에는 앱 버킷의 공개 차단, BucketOwnerEnforced, AES256, HTTPS 강제,
Versioning이 이미 정의돼 있다. 실제 배포 상태를 이번 코드가 조회하거나 보장하지는 않는다.
같은 파일의 이전 객체 버전 보존은 7일이다. 배치마다 다른 key를 사용하므로 복구 대상은 별개 key로 남는다.
현재 key의 배치가 자동 정리되는 규칙은 아니며, 보존 정책/비용 관리가 필요하다.
프로젝트의 5GB 계획을 고려해 활성·직전 정상 배치를 보호하고 나머지 배치의 정리 절차를 후속으로 정한다.
이번 도구는 S3 객체를 삭제하거나 lifecycle을 바꾸지 않는다.

- 업로더 역할: catalog/<환경>/batches/의 필요한 Put/Get 검증 권한. Delete·ACL·공개 권한 불필요.
- Catalog importer 역할: 검증된 curated/validation 및 필요한 참조 객체의 읽기 권한.
- Catalog API 런타임: DB 조회. 원천 S3 쓰기 권한 불필요.
- combination API 런타임: 상품 원천 접근 권한 없이 CAT-I02 사용.
- CloudFront/OAC: 화면·이미지 경로만 허용. **catalog/*를 배포 대상으로 열지 않음.** 기존 Terraform TODO도 이를 요구한다.

생성 이미지는 별도 `media/combination/<환경>/generated/<imageId>/<version>.<ext>` prefix를 권장한다.
이미지 본체는 S3, 이미지 key/조건·모델 버전/카드 연결은 해당 서비스 DB에 저장하는 후속 기능이다.
이미지 생성·캐시·presigned URL·CloudFront 정책 구현은 상품 초기 적재인 이 이슈에 포함하지 않는다.

## 실행과 후속

가상 준비 결과를 확인(임시 파일은 정리, AWS 접근 없음):

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/prepare_catalog_s3_batch.py --demo
```

실제 입력 준비 예시(경로·버킷 이름은 인프라 제공값으로 변경):

```powershell
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/prepare_catalog_s3_batch.py `
  --products C:/PRIVATE_DATA/products.jsonl `
  --attribute-dictionary C:/PRIVATE_DATA/attribute-dictionary.json `
  --allergen-dictionary C:/PRIVATE_DATA/allergen-code-dictionary.json `
  --allergen-evidence C:/PRIVATE_DATA/allergen-evidence.jsonl `
  --output C:/PRIVATE_BATCHES/batch-001 `
  --bucket ACTUAL_APP_BUCKET --environment dev --dataset-version dy-department-json-v2.0.1
```

선택 입력: --recipes / --ingredient-links / --ingredient-dictionary. 이전 검증과 같은 범위가 필요하면 모두 제공한다.
`--attribute-dictionary`는 기존 입력과의 호환을 위해 선택 인자지만, 현재 공유본을 Catalog에 적재할 때는 반드시 제공한다.
사전은 JSON 배열·고유 양의 정수 ID를 검사하고 원본 바이트·건수·해시를 summary와 배치에 함께 기록한다.
이 검사는 상품 속성 연결의 전수 검증이나 취향 의미 검수를 대신하지 않는다.
출력은 준비 계획이며 status=PREPARED_NOT_UPLOADED, activationAllowed=false다.

## v2.0.1 공유본 재검증

공유 ZIP을 먼저 [로컬 ZIP 통합 검증](catalog-v2.0.1-review.md)으로 검사한다.
소스 manifest와 배치 manifest는 서로 다른 문서다. 소스 manifest는 공유본 전체 13개 파일을 식별하고,
배치 manifest는 CLI에 제공한 상품·사전·근거와 생성된 curated/validation 파일만 식별한다.
RULES.md·eligibility-source.jsonl·소스 manifest 등은 이 CLI가 S3에 포함하지 않는다.
정책·원천 이력이 포함된 공유 ZIP과 해시를 담당자가 비공개 보관하고 배치 작업 이력에 연결해야 한다.
`--dataset-version`은 호출자가 지정하는 라벨이므로 그 값만으로 소스 ZIP 무결성이 검증되지는 않는다.

원천 `recommendable`은 보존한다. 명시적인 `project_candidate_eligible=true`는 기존 후보 판정에서
지원하며, 원천 false·품절·판매 상태 미확인·0원 상품의 제외 규칙은 유지한다.
원본 v2.0.0을 이 CLI가 자동 보정하지 않으며, 정책이 적용된 v2.0.1 파일을 입력해야 한다.
초기 재고 생성값은 실제 재고 증거가 아니다. Catalog는 최초 적재 후 현재 운영 재고로 판단하고
재적재 시 주문으로 변경된 재고를 초기값으로 덮어쓰지 않아야 한다. 이 importer 변경은 #172에서 확인한다.

```powershell
# 업로드 전 파일 재검사와 순서 확인
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/prepare_catalog_s3_batch.py `
  --verify-package C:/PRIVATE_BATCHES/batch-001
# 실제 업로더가 반환한 증빙을 받은 뒤, 기존 대조 입력으로 변환
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/prepare_catalog_s3_batch.py `
  --verify-package C:/PRIVATE_BATCHES/batch-001 --receipt C:/PRIVATE_REPORTS/upload-receipt.json
```

기존 [대조 도구](catalog-load-verification.md)의 batch-evidence에 생성된 batchEvidence를 사용하고
Catalog 담당자의 동일 배치 DB 집계를 추가한다. candidate-evidence와 catalogVersion도 새 배치 버전으로 맞춘다.

후속 순서:
1. 인프라: prefix IAM/CloudFront 차단 검토, 계획을 수행하는 업로더와 실제 업로드 증빙 연결.
2. Catalog: manifest/체크섬/VersionId 고정 importer, 원천→DB 변환, 배치 집계와 활성화/복구 구현.
3. 공동: 실제 상품 배치로 source→loadable→S3→DB 대조와 CAT-I02 점검. 이때 실제 적재 완료 판정.
4. 포장량·SKU 계약 및 시연 추천 로직 이관은 별도 후속 이슈. 이미지 S3 기능도 별도.

실제 업로드·DB 적재·전달 데이터는 로컬/비공개로 유지한다. GitHub에는 코드·계약·가상 테스트만 올린다.

최신 검증(2026-12-23): Python 3.11.9에서 실제 v2.0.1 ZIP 검증을 포함한 전체 테스트
185개·하위 검증 138건과 변경 Python Ruff 검사 통과.
자세한 범위는 [검수 기록](catalog-v2.0.1-review.md)을 따른다. 실제 AWS 업로드·배포·DB 적재는 실행하지 않았다.
