# 인프라 검토 요청: 상품 배치 검증과 combination 이미지 S3 권한

관련: #172, 선행 PR #171. 현재 브랜치는 feat/2.1.9-catalog-load-integration-verification.
이 문서는 설정 요구사항과 정책 **검토 예시**다. IAM/Terraform 변경이나 실제 권한 부여를 하지 않았다.
PR은 인프라와 계약을 검토하는 용도로 먼저 열고, 선행 코드·권한·실행 검증 확인 전에는 머지하지 않는다.

## 먼저 확인할 현재 코드 상태

| 항목 | 현재 상태 |
| --- | --- |
| 상품 배치 업로드/검증 SDK 어댑터 | catalog_integration.py 및 run_catalog_load_integration.py에 구현 |
| 버킷 설정 읽기 점검 | bucket-check 동작은 #171 없이도 실행 가능 |
| 실제 배치 업로드·후보 검증 | #171의 준비/대조 코드가 현재 브랜치에 없어 선행 반영 필요 |
| 이미지 생성 | CloudflareImageClient.generate_image가 bytes 반환 |
| 생성 이미지 S3 저장·재사용 | 아직 구현하지 않음. IAM 부여만으로 자동 저장되지 않음 |
| AWS SDK 설치 위치 | requirements-integration.txt의 operator 도구 전용. 기본 API 이미지에는 boto3 미설치 |
| 이미지 S3 환경변수 | 현재 Settings에 관련 필드 없음. 아래 변수는 후속 제안이며 아직 소비되지 않음 |
| ECS Task Role | 현재 checkout의 Terraform/배포 파일 검색에서는 task_role_arn/taskRoleArn 연결을 확인하지 못함 |

현재 문서만 보고 이미지 저장이 배포 완료됐다고 판단하지 않는다.
이미지 저장 기능을 구현할 후속 PR에서 Settings·SDK 의존성·저장 코드·DB 메타데이터를 함께 연결해야 한다.

## 1. 공통 값과 인프라 확인 요청

| 값 | 전달받은 값 / 제안 | 코드에서 사용하는 위치 |
| --- | --- | --- |
| S3 bucket | `<앱 버킷>` | bucket-check의 --bucket, 배치 manifest.bucket |
| AWS region | ap-northeast-2 | CLI --region → boto3 client의 region_name |
| 예상 bucket owner | `<계정 번호>`, 인프라 제공값 사용 | CLI --expected-owner → ExpectedBucketOwner |
| 개발 상품 배치 prefix | catalog/dev/batches/ | #171의 배치 key 규칙 |
| 개발 생성 이미지 prefix | images/combination/dev/ | 인프라 리뷰로 확정한 이미지 저장 경로 |
| Task Role ARN | 인프라가 확정·공유 | ECS task definition의 taskRoleArn |
| 개인 로컬 접근 방식 | 인프라가 SSO/profile/역할 방식 안내 | Boto3 표준 credential provider chain |

공개 문서에는 실제 버킷 이름·계정 번호를 기록하지 않는다. 예시의 placeholder는 실행 환경에서만 치환한다.
버킷 이름 자체가 소유자 확인 증거는 아니다. 인프라 담당자가 확인한 계정을 사용한다.
bucket/region/prefix/role ARN은 설정 정보다. Secret Access Key나 세션 토큰은 이 문서에 기록하지 않는다.
dev 권한에 stage/prod prefix를 함께 열지 않는다. 환경이 늘면 역할과 prefix를 환경별로 검토한다.

## 2. 상품 업로드·검증 실행자 권한: 현재 코드 기준

이 역할은 로컬 operator 또는 별도 배치 태스크용이다. combination API의 일반 이미지 역할과 분리한다.

| 코드의 AWS API | 필요한 IAM action | 리소스 |
| --- | --- | --- |
| GetBucketVersioning | s3:GetBucketVersioning | 버킷 ARN |
| GetPublicAccessBlock | s3:GetBucketPublicAccessBlock | 버킷 ARN |
| PutObject + IfNoneMatch=* + SHA256 + AES256 | s3:PutObject | catalog/dev/batches/* 객체 ARN |
| HeadObject로 기존 객체의 VersionId 확인 | s3:GetObject | 같은 객체 ARN |
| GetObject에 VersionId 지정, 본문 재해시 | s3:GetObjectVersion | 같은 객체 ARN |

버킷 점검만 한다면 첫 두 action만 있으면 된다. 읽기 재검증만 하는 실행자에게 PutObject를 줄 필요는 없다.
ListBucket, DeleteObject, PutObjectAcl, 버킷 생성·정책/버전 관리 변경 권한은 현재 코드에 필요하지 않다.
GetBucketLocation도 현재 코드는 호출하지 않고 --region을 명시한다.
현재 계약은 SSE-S3(AES256)다. SSE-KMS로 변경하면 별도 키 정책·권한·코드 검토가 필요하다.

검토용 identity policy 예시(실제 역할과 Terraform 연결은 인프라 담당):

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "ReadBucketGuardrails",
      "Effect": "Allow",
      "Action": ["s3:GetBucketVersioning", "s3:GetBucketPublicAccessBlock"],
      "Resource": "arn:aws:s3:::<앱 버킷>"
    },
    {
      "Sid": "VerifyAndWriteDevCatalogBatches",
      "Effect": "Allow",
      "Action": ["s3:PutObject", "s3:GetObject", "s3:GetObjectVersion"],
      "Resource": "arn:aws:s3:::<앱 버킷>/catalog/dev/batches/*"
    }
  ]
}
```

조건부 쓰기는 현재 클라이언트가 명시한다. 이 예시만으로 다른 클라이언트의 덮어쓰기를 정책적으로 막는 것은 아니다.
필요한 버킷 정책 강제와 기존 정책·permissions boundary·SCP의 충돌은 인프라에서 별도로 검토한다.
Versioning Enabled와 Public Access Block 네 값이 모두 true여야 업로드 어댑터가 진행한다.

## 3. combination 이미지 Task Role: 후속 코드용 권한

배포한 combination 애플리케이션이 S3를 호출하려면 **Task Role**에 붙인다.
ECR pull/로그/기동용 **Execution Role**에만 추가해서는 애플리케이션 권한이 되지 않는다.
ECS task definition의 taskRoleArn, ecs-tasks.amazonaws.com 신뢰 관계와 계정/리소스 범위를 인프라에서 설정한다.

최초 이미지 업로드에 필요한 최소 identity policy 예시:

```json
{
  "Version": "2012-10-17",
  "Statement": [
    {
      "Sid": "WriteGeneratedCombinationImagesDev",
      "Effect": "Allow",
      "Action": "s3:PutObject",
      "Resource": "arn:aws:s3:::<앱 버킷>/images/combination/dev/*"
    }
  ]
}
```

인프라 리뷰 기준 이미지 Task Role은 이 prefix의 **s3:PutObject만** 부여한다.
후속 이미지 재사용은 DB에 저장한 key/생성 조건 버전으로 판단하고, 화면 제공은 CloudFront로 처리한다.
애플리케이션이 HeadObject/GetObject로 이미지를 확인하는 방식은 현재 권한 계약에 포함하지 않는다.
CloudFront OAC의 이미지 읽기 권한은 별도의 bucket policy 책임이다.
이 역할에 catalog/* 읽기·쓰기 권한, 이미지 Delete/List/ACL 변경 권한을 기본으로 주지 않는다.

후속 이미지 코드에서 사용할 설정 제안(현재 Settings에서 아직 읽지 않음):

```text
AWS_DEFAULT_REGION=ap-northeast-2
S3_IMAGE_BUCKET=<앱 버킷>
S3_IMAGE_PREFIX=images/combination/dev/
S3_EXPECTED_BUCKET_OWNER=<계정 번호>
```

AWS_DEFAULT_REGION은 SDK 표준 설정이다. 나머지 변수명은 후속 구현 PR에서 Settings와 매핑한다.
Task Role을 쓰는 ECS에는 AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY를 공용 .env로 전달하지 않는다.
SDK가 태스크의 임시 자격증명을 사용하게 한다.
taskRoleArn은 ECS task definition 설정이며 애플리케이션에 별도 ROLE_ARN 환경변수를 넣는 것으로 대체하지 않는다.
이미지 key·모델/조건 버전·카드 연결을 DB에 보관하고, 파일 본체는 S3에 저장하는 기능은 별도 구현한다.
실제 파일 형식/확장자는 생성 결과의 검증된 MIME에 맞춰 결정하며 현재 코드가 WebP 변환을 한다고 가정하지 않는다.

이미지 생성 자체는 현재 CloudflareImageClient 기준 CLOUDFLARE_ACCOUNT_ID, CLOUDFLARE_API_TOKEN,
CLOUDFLARE_IMAGE_MODEL을 사용한다(모델은 코드 기본값 있음). 이 중 API 토큰은 secret으로 주입하며
S3 IAM 권한과 별개다. 최종 이미지 공급자가 변경되면 후속 구현에서 해당 설정도 함께 재검토한다.
태스크가 private subnet에 있다면 S3에 도달할 라우팅/endpoint 또는 NAT 등 네트워크 연결도 필요하다.
Cloudflare 이미지 생성의 외부 HTTPS 통신은 S3 endpoint만으로 해결되지 않으므로 별도로 확인한다.

## 4. Catalog와 공개 경로의 책임

- Catalog importer: 확인된 배치의 curated/validation 및 실제 필요한 참조 파일만 읽는 실행 역할.
  import에 필요한 참조 범위는 Catalog 담당자와 manifest 기준으로 확정한다.
- Catalog API 런타임: 현재 DB를 조회하는 기능에 원천 S3 전체 접근 권한은 불필요.
- combination 런타임: 상품 후보는 CAT-I02로 받으며 Catalog DB/원본 S3를 직접 조회하지 않음.
- CloudFront: 인프라 리뷰에 따라 images/와 community/만 공개 경로로 사용한다. catalog/*는 열지 않는다.
  Public Access Block=true만으로 서비스 principal의 잘못된 OAC 경로 허용까지 검사되는 것은 아니다.
- INTERNAL_API_KEY는 Catalog 내부 호출용 비밀이다. AWS IAM 자격증명과 다른 값이다.
  현재 probe는 프로세스 환경변수에서만 읽는다. 인프라의 승인된 secret 주입 방식으로 공급한다.

## 5. 현재 도구 실행에 필요한 값

현재 operator CLI는 .env를 자동 로딩하지 않는다. AWS 인증은 실행 환경의 역할/승인된 profile을 사용한다.
개인에게는 개발용 SSO/profile과 필요한 권한을 안내하고, 인프라 담당자의 관리자 키를 팀 전체에 공유하지 않는다.
Task Role을 배포에 추가해도 개발자 PC나 Codex 실행 계정이 자동으로 인증되는 것은 아니다.

현재 도구의 인자/입력:

| 입력 | 필요한 동작 | 비고 |
| --- | --- | --- |
| --bucket / --region / --expected-owner | bucket-check | 모두 일반 설정값 |
| --package | upload / verify-s3 / probe | #171이 준비한 저장소 밖 배치 디렉터리 |
| --execute-upload / --output | upload | 명시적 실행, 저장소 밖 새 증빙 파일 |
| --receipt | verify-s3 | 업로드 결과의 receipt 객체를 담은 JSON |
| --catalog-db-evidence | DB 건수 대조 | Catalog가 제공한 동일 배치 집계, DB 접속 문자열 아님 |
| --catalog-base-url / --probe-input | probe | 승인된 내부 주소와 대표 재료 계산 입력 |
| INTERNAL_API_KEY | probe | secret, CLI 인자·문서·로그로 전달하지 않음 |
| AWS_PROFILE | 개인 로컬 실행에서 profile을 사용할 때 | 실제 profile 이름/SSO 로그인 방법은 인프라 안내 |

AWS_CREDENTIALS_NOT_AVAILABLE는 SDK 인증 정보를 찾지 못했다는 뜻이며 버킷 권한 판정까지 진행한 것이 아니다.
브라우저 콘솔 로그인은 Python SDK 인증 설정을 대신하지 않는다.

```powershell
cd C:\yorijori_be\backend
.\combination-service\.venv\Scripts\python.exe -m pip install -r combination-service/requirements-integration.txt
# 필요한 경우 먼저 인프라가 안내한 개인 SSO/profile 로그인 수행
.\combination-service\.venv\Scripts\python.exe combination-service/scripts/run_catalog_load_integration.py `
  --operation bucket-check --bucket "<앱 버킷>" `
  --region ap-northeast-2 --expected-owner "<계정 번호>"
```

이 명령은 버킷 설정만 읽는다. 실제 배치 쓰기는 별도 upload 동작이며 기본 실행에서 시작되지 않는다.
현재 도구는 scripts와 별도 SDK가 필요한 운영자 프로그램이다. 기본 API 최종 Docker 이미지에는 scripts와
boto3가 없으므로 그 이미지에 IAM만 붙여 operator CLI가 실행된다고 가정하지 않는다.
태스크로 실행하려면 후속 operator 이미지/명령·SDK 패키징을 별도로 준비해야 한다.

## 6. 인프라 검토 시 답변할 항목

리뷰 반영: 인프라 담당자는 실제 bucket-check에서 BUCKET_GUARDRAILS_READY를 확인했다고 보고했다.
이는 리뷰어의 버킷 점검 결과이며 상품 업로드·DB 적재·CAT-I02 검증 완료를 의미하지 않는다.
상품 배치는 인프라 담당자가 본인 실행 계정으로 업로드하고 증빙을 제공한다.
combination 담당자는 그 증빙과 Catalog 담당자의 DB 집계로 대조·후보 검증을 진행한다.

- [ ] 버킷·리전·소유 계정 확인, dev prefix 승인
- [ ] 개인/배치 실행자의 인증 방식과 역할, SDK 실행 가능한 네트워크 경로
- [ ] 위 bucket-check 및 상품 배치 업로드·검증 최소 권한의 역할 분리
- [ ] 이미지용 combination Task Role ARN과 ECS task definition 연결 계획
- [ ] 화면·이미지 CloudFront 정책에서 catalog/* 제외 확인
- [ ] Catalog importer 역할/배치 집계 제공 방식 확인
- [ ] 이미지 저장 코드/SDK·환경변수 후속 PR과 operator 이미지 패키징 구분

실제 S3 업로드/이미지 저장/DB 적재가 된 뒤 검증 결과를 추가한다.
이 문서와 정책 예시만으로 #172를 완료 처리하지 않는다.
실행 순서는 [통합 검증 문서](catalog-load-integration.md)를 참고한다.

AWS 공식 근거:
- [ECS Task Role](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/task-iam-roles.html)
- [S3 API별 IAM 권한](https://docs.aws.amazon.com/AmazonS3/latest/userguide/using-with-s3-policy-actions.html)
- [Boto3 자격증명 검색](https://docs.aws.amazon.com/boto3/latest/guide/credentials.html)
