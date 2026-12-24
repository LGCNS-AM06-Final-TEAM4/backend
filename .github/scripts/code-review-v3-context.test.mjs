import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import {
  DEFAULT_ORCAROUTER_MODELS,
  GLOBAL_DEADLINE_MS,
  REQUEST_TIMEOUT_MS,
  REVIEW_MARKER,
  createDeadline,
  filterFreeModels,
  isFreeModelId,
  isNoOpSuggestion,
  resolveProviders,
} from './review/shared.mjs';

import {
  MAX_CHUNKS,
  buildDiffContext,
  chunkReviewFiles,
  collectLocalFileContexts,
  collectOneHopContext,
  extractDependencySummary,
  fetchIncrementalFiles,
  fetchLinkedIssues,
  fetchPrDiscussions,
  filterIncrementalFilesToPr,
  formatReviewMarker,
  parseLastReviewedSha,
  parseLinkedIssueNumbers,
} from './review/context.mjs';

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function makeTempRepo(filesMap) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'yorijori-review-ctx-'));
  for (const [relPath, content] of Object.entries(filesMap)) {
    const abs = path.join(dir, relPath);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, content, 'utf8');
  }
  return dir;
}

// =========================================================================
// PR 1: shared.mjs + context.mjs 독립 테스트
// =========================================================================

test('PR1-1: 유료 모델 차단 및 ALLOW_FALLBACK_PROVIDER 미설정 시(ORCAROUTER_API_KEY 공백 포함) OpenRouter 차단', () => {
  assert.equal(REQUEST_TIMEOUT_MS, 150_000);
  assert.equal(GLOBAL_DEADLINE_MS, 480_000);
  assert.equal(isFreeModelId('deepseek/deepseek-v4.1-flash-1214-free'), true);
  assert.equal(isFreeModelId('openai/gpt-4o'), false);
  assert.equal(isFreeModelId('anthropic/claude-opus-4'), false);

  const warned = [];
  const filtered = filterFreeModels(
    ['openai/gpt-4o', 'deepseek/deepseek-v4.1-flash-1214-free', 'google/gemini-2.5-pro'],
    { warn: (m) => warned.push(m) },
    'orcarouter',
  );
  assert.deepEqual(filtered, ['deepseek/deepseek-v4.1-flash-1214-free']);
  assert.equal(warned.length, 2);

  // OrcaRouter + OpenRouter 둘 다 있을 때 ALLOW_FALLBACK_PROVIDER 미설정 -> OrcaRouter만 사용
  const resolvedWithOrca = resolveProviders({
    env: { ORCAROUTER_API_KEY: 'orca-k', OPENROUTER_API_KEY: 'open-k' },
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    logger: { log() {}, warn() {} },
  });
  assert.deepEqual(resolvedWithOrca.providers.map((p) => p.name), ['orcarouter']);
  assert.deepEqual(resolvedWithOrca.providers[0].models, DEFAULT_ORCAROUTER_MODELS);

  // Minor 1 회귀: ORCAROUTER_API_KEY가 비어 있어도 ALLOW_FALLBACK_PROVIDER !== 'true'이면 OpenRouter 자동 활성화 차단
  const resolvedOnlyOpenNoFlag = resolveProviders({
    env: { ORCAROUTER_API_KEY: '', OPENROUTER_API_KEY: 'open-k' },
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    logger: { log() {}, warn() {} },
  });
  assert.deepEqual(resolvedOnlyOpenNoFlag.providers, []);

  // ALLOW_FALLBACK_PROVIDER=true 명시 시 OpenRouter 활성화
  const resolvedOptIn = resolveProviders({
    env: { ORCAROUTER_API_KEY: 'orca-k', OPENROUTER_API_KEY: 'open-k', ALLOW_FALLBACK_PROVIDER: 'true' },
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    logger: { log() {}, warn() {} },
  });
  assert.deepEqual(resolvedOptIn.providers.map((p) => p.name), ['orcarouter', 'openrouter']);

  // 줄별 공백 정규화 no-op 및 전역 데드라인
  assert.equal(isNoOpSuggestion('  const a = 1;  \n  const b = 2;\t', 'const a = 1;\n    const b = 2;'), true);
  assert.equal(isNoOpSuggestion('const a = 1;\nconst b = 2;', 'const a = 1;\nconst b = 3;'), false);

  let now = 1_000;
  const deadline = createDeadline(500, () => now);
  assert.equal(deadline.remainingMs(), 500);
  now = 1_600;
  assert.equal(deadline.isExpired(), true);
  assert.equal(deadline.capTimeout(REQUEST_TIMEOUT_MS), 0);
});

test('PR1-2: 로컬 체크아웃 컨텍스트, 1-hop Java/Python/형제 yml/.github, 의존성 버전 추출 및 예산 절단', () => {
  const bigContent = Array.from({ length: 400 }, (_, i) => `// line ${i + 1} ${'x'.repeat(30)}`).join('\n');
  const tmpDir = makeTempRepo({
    'build.gradle': 'java { toolchain { languageVersion = JavaLanguageVersion.of(17) } }',
    'gradle/libs.versions.toml': '[versions]\nspringBoot = "4.1.3"\nspringCloud = "2025.1.5"\n',
    'docker-compose.local.yml': 'services:\n  postgres:\n    image: postgres:18-alpine\n  valkey:\n    image: valkey/valkey:8.1-alpine\n',
    'order-service/build.gradle': 'dependencies { implementation libs.spring.cloud.starter.circuitbreaker.resilience4j\n implementation libs.spring.boot.starter.flyway }',
    'order-service/src/main/java/com/yorijori/order/OrderService.java':
      'package com.yorijori.order;\nimport com.yorijori.order.OrderRepository;\nimport com.yorijori.common.exception.BusinessException;\npublic class OrderService {}',
    'order-service/src/main/java/com/yorijori/order/OrderRepository.java':
      'package com.yorijori.order;\npublic interface OrderRepository {}',
    'common/src/main/java/com/yorijori/common/exception/BusinessException.java':
      'package com.yorijori.common.exception;\npublic class BusinessException extends RuntimeException {}',
    'order-service/src/main/resources/application.yml': 'resilience4j:\n  circuitbreaker:\n    instances:\n      default:\n        sliding-window-size: 10\n',
    'order-service/src/main/resources/application-prod.yml': 'spring:\n  jpa:\n    hibernate:\n      ddl-auto: validate\n',
    'combination-service/requirements.txt': 'fastapi==0.168.3\npydantic-settings==2.16.4\n',
    'combination-service/app/api/routes.py': 'from app.core.config import settings\ndef health(): return True\n',
    'combination-service/app/core/config.py': 'class Settings:\n    LLM_MODE = "mock"\n',
    '.github/workflows/backend-ci.yml': 'name: backend-ci\non: [pull_request]\n',
    '.github/workflows/code-review.yml': 'name: code-review\non: [pull_request]\n',
    'order-service/src/main/java/com/yorijori/order/BigClass.java': bigContent,
  });

  try {
    const files = [
      { filename: 'order-service/src/main/java/com/yorijori/order/OrderService.java', status: 'modified', patch: '@@ -1,2 +1,3 @@\n+class OrderService {}' },
      { filename: 'order-service/src/main/java/com/yorijori/order/BigClass.java', status: 'modified', patch: '@@ -200,1 +200,2 @@\n+// changed' },
      { filename: 'combination-service/app/api/routes.py', status: 'modified', patch: '@@ -1,1 +1,2 @@\n+pass' },
      { filename: '.github/workflows/code-review.yml', status: 'modified', patch: '@@ -1,1 +1,2 @@\n+  issues: read' },
      { filename: '../outside-secret.txt', status: 'modified', patch: '@@ -1,1 +1,1 @@\n+nope' },
    ];

    const localCtx = collectLocalFileContexts({ files, repoRoot: tmpDir, maxFileChars: 2_000, totalBudget: 6_000 });
    assert.ok(localCtx.fullFileMap.has('order-service/src/main/java/com/yorijori/order/OrderService.java'));
    assert.equal(localCtx.fullFileMap.has('../outside-secret.txt'), false, 'path traversal 차단');

    const bigEntry = localCtx.fileContexts.find((f) => f.path.endsWith('BigClass.java'));
    assert.ok(bigEntry);
    assert.equal(bigEntry.truncated, true);
    assert.ok(bigEntry.content.includes('Lines 1..'));
    assert.ok(bigEntry.content.includes('line 200'));

    const oneHop = collectOneHopContext({ files, repoRoot: tmpDir });
    const refPaths = oneHop.references.map((r) => r.path);
    assert.ok(refPaths.includes('order-service/src/main/java/com/yorijori/order/OrderRepository.java'));
    assert.ok(refPaths.includes('common/src/main/java/com/yorijori/common/exception/BusinessException.java'));
    assert.ok(refPaths.includes('order-service/src/main/resources/application.yml'));
    assert.ok(refPaths.includes('order-service/src/main/resources/application-prod.yml'));
    assert.ok(refPaths.includes('order-service/build.gradle'));
    assert.ok(refPaths.includes('combination-service/app/core/config.py'));
    assert.ok(refPaths.includes('.github/workflows/backend-ci.yml'));
    assert.equal(refPaths.includes('.github/workflows/code-review.yml'), false);

    const deps = extractDependencySummary({ files, repoRoot: tmpDir });
    assert.ok(deps.includes('Java: 17'));
    assert.ok(deps.includes('Spring Boot: 4.1.3'));
    assert.ok(deps.includes('Spring Cloud: 2025.1.5'));
    assert.ok(deps.includes('postgres:18-alpine'));
    assert.ok(deps.includes('valkey/valkey:8.1-alpine'));
    assert.ok(deps.includes('resilience4j'));
    assert.ok(deps.includes('fastapi==0.168.3'));
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PR1-3: 연결 이슈 파싱, GraphQL reviewThreads 조회, GraphQL 실패 시 REST in_reply_to_id 폴백', async () => {
  assert.deepEqual(
    parseLinkedIssueNumbers('Closes #31, fixes #32, Resolves #33, Closes #31, Fixes #34'),
    [31, 32, 33],
  );

  const linked = await fetchLinkedIssues({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    prBody: 'Closes #31',
    token: 'gh-tok',
    fetchImpl: async (url) => {
      if (url.endsWith('/issues/31')) {
        return jsonResponse({ number: 31, title: '주문 서비스 서킷브레이커 설정', body: 'B'.repeat(2_000) });
      }
      return new Response('not found', { status: 404 });
    },
    logger: { log() {}, warn() {} },
  });
  assert.equal(linked.issues.length, 1);
  assert.equal(linked.issues[0].body.length, 1_200);

  const gqlDisc = await fetchPrDiscussions({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    prNumber: 32,
    token: 'gh-tok',
    existingIssueComments: [
      { user: { type: 'Bot', login: 'github-actions[bot]' }, body: `${REVIEW_MARKER}\n요약` },
      { user: { type: 'User', login: 'minseo' }, body: '이 PR은 1단계 분할 PR입니다.' },
    ],
    fetchImpl: async (url) => {
      if (url === 'https://api.github.com/graphql') {
        return jsonResponse({
          data: {
            repository: {
              pullRequest: {
                reviewThreads: {
                  nodes: [
                    {
                      isResolved: true,
                      path: 'order-service/src/main/resources/application.yml',
                      line: 75,
                      comments: {
                        nodes: [
                          { databaseId: 10, author: { login: 'github-actions[bot]' }, body: '**[Major] minimum-number-of-calls 미지정**' },
                          { databaseId: 11, author: { login: 'minseo' }, body: '의도된 설정입니다.' },
                        ],
                      },
                    },
                  ],
                },
              },
            },
          },
        });
      }
      return new Response('not found', { status: 404 });
    },
    logger: { log() {}, warn() {} },
  });
  assert.equal(gqlDisc.source, 'graphql');
  assert.equal(gqlDisc.threads.length, 1);
  assert.ok(gqlDisc.text.includes('[해결됨]'));
  assert.ok(gqlDisc.text.includes('의도된 설정입니다.'));
  assert.equal(gqlDisc.text.includes(REVIEW_MARKER), false);

  const restDisc = await fetchPrDiscussions({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    prNumber: 32,
    token: 'gh-tok',
    existingIssueComments: [],
    existingReviewComments: [
      { id: 100, path: 'App.java', line: 10, user: { login: 'github-actions[bot]' }, body: '**[Major] 체크**' },
      { id: 101, in_reply_to_id: 100, path: 'App.java', line: 10, user: { login: 'junseo' }, body: '의도한 동작입니다.' },
    ],
    fetchImpl: async (url) => {
      if (url === 'https://api.github.com/graphql') return new Response('forbidden', { status: 403 });
      return jsonResponse([]);
    },
    logger: { log() {}, warn() {} },
  });
  assert.equal(restDisc.source, 'rest_fallback');
  assert.equal(restDisc.threads.length, 1);
  assert.equal(restDisc.threads[0].comments.length, 2);
});

test('PR1-4: SHA 마커, Major 1 증분 Compare(병합 커밋/diverged 폴백 + PR /files 교집합 필터), 청킹(<=3), 빈 diff 가드', async () => {
  const markerWithSha = formatReviewMarker('a1b2c3d4e5f6');
  assert.equal(markerWithSha, '<!-- yorijori-code-review sha:a1b2c3d4e5f6 -->');
  assert.equal(parseLastReviewedSha(`${markerWithSha}\n### 요약`), 'a1b2c3d4e5f6');
  assert.equal(parseLastReviewedSha(`${REVIEW_MARKER}\n### 레거시 요약`), null);

  // 정상 증분 (단일 부모 커밋)
  const incOk = await fetchIncrementalFiles({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    baseSha: 'aaaa111',
    headSha: 'bbbb222',
    token: 'gh-tok',
    fetchImpl: async () =>
      jsonResponse({
        status: 'ahead',
        commits: [{ sha: 'bbbb222', parents: [{ sha: 'aaaa111' }] }],
        files: [{ filename: 'A.java', patch: '@@ -1,1 +1,2 @@\n class A {\n+ int x;\n }' }],
      }),
    logger: { log() {}, warn() {} },
  });
  assert.equal(incOk.length, 1);

  // Major 1 회귀: 병합 커밋(parents.length > 1) 포함 시 null 반환(전체 PR diff 폴백)
  const incMerge = await fetchIncrementalFiles({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    baseSha: 'aaaa111',
    headSha: 'mmmm999',
    token: 'gh-tok',
    fetchImpl: async () =>
      jsonResponse({
        status: 'ahead',
        commits: [{ sha: 'mmmm999', parents: [{ sha: 'aaaa111' }, { sha: 'dev0000' }] }],
        files: [{ filename: 'FromDevelop.java', patch: '@@ -1,1 +1,2 @@\n+x' }],
      }),
    logger: { log() {}, warn() {} },
  });
  assert.equal(incMerge, null, '병합 커밋 포함 Compare는 전체 PR diff로 폴백해야 합니다');

  // diverged 상태 폴백
  const incDiverged = await fetchIncrementalFiles({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    baseSha: 'aaaa111',
    headSha: 'dddd444',
    token: 'gh-tok',
    fetchImpl: async () => jsonResponse({ status: 'diverged', files: [] }),
    logger: { log() {}, warn() {} },
  });
  assert.equal(incDiverged, null);

  // Major 1 회귀: 증분 파일과 PR /files 교집합 + PR diff 밖 헝크 제거
  const prFiles = [
    { filename: 'InPr.java', status: 'modified', patch: '@@ -10,2 +10,3 @@\n line10\n+line11\n line12' },
  ];
  const prMeta = buildDiffContext(prFiles);
  const incFiltered = filterIncrementalFilesToPr(
    [
      { filename: 'OutsidePr.java', status: 'modified', patch: '@@ -1,1 +1,2 @@\n+noise' },
      {
        filename: 'InPr.java',
        status: 'modified',
        patch: '@@ -1,1 +1,2 @@\n+out_of_pr_hunk\n@@ -10,2 +10,3 @@\n line10\n+line11\n line12',
      },
    ],
    prFiles,
    prMeta.validLinesByPath,
  );
  assert.equal(incFiltered.length, 1);
  assert.equal(incFiltered[0].filename, 'InPr.java');
  assert.equal(incFiltered[0].patch.includes('out_of_pr_hunk'), false);
  assert.ok(incFiltered[0].patch.includes('+line11'));

  // 대형 PR 청킹 (최대 3청크)
  const bigPatch = `@@ -1,1 +1,200 @@\n${Array.from({ length: 200 }, (_, i) => `+  String line${i} = "${'z'.repeat(40)}";`).join('\n')}`;
  const manyFiles = [
    { filename: 'order-service/A.java', status: 'modified', patch: bigPatch },
    { filename: 'catalog-service/B.java', status: 'modified', patch: bigPatch },
    { filename: 'identity-service/C.java', status: 'modified', patch: bigPatch },
    { filename: 'community-service/D.java', status: 'modified', patch: bigPatch },
    { filename: 'gateway/E.java', status: 'modified', patch: bigPatch },
  ];
  const chunks = chunkReviewFiles(manyFiles);
  assert.ok(chunks.length >= 2 && chunks.length <= MAX_CHUNKS);
  assert.equal(chunks.flat().length, 5);

  // 단일 초대형 파일 축약 시 빈 diff 가드
  const ultraHugePatch = `@@ -0,0 +1,2000 @@\n${Array.from({ length: 2000 }, (_, i) => `+  int v${i} = ${i};`).join('\n')}`;
  const compactCtx = buildDiffContext([{ filename: 'Huge.java', status: 'added', patch: ultraHugePatch }], 1_000);
  assert.equal(compactCtx.truncated, true);
  assert.ok(compactCtx.diffText.includes('### File: Huge.java'));
  assert.ok(compactCtx.diffText.includes('[L1]'));
});
