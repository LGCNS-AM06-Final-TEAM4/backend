import test from 'node:test';
import assert from 'node:assert/strict';

import {
  DISCORD_COLORS,
  buildReviewDiscordPayload,
  classifyBackendDomains,
  extractServiceBadges,
  isValidDiscordWebhookUrl,
  notifyDiscordReview,
  resolveDomainWebhooks,
  sendDiscordEmbed,
} from './review/discord.mjs';
import { handleDiscordEvent } from './discord-notify.mjs';
import { runCodeReview } from './code-review.mjs';

const PR_WEBHOOK = 'https://discord.com/api/webhooks/111111111/pr-review-secret-token-abc';
const CI_WEBHOOK = 'https://discord.com/api/webhooks/222222222/ci-alert-secret-token-xyz';
const BE_WEBHOOK = 'https://discordapp.com/api/webhooks/333333333/be-feed-secret-token-999';
const AI_WEBHOOK = 'https://discord.com/api/webhooks/444444444/ai-feed-secret-token-444';
const INFRA_WEBHOOK = 'https://discord.com/api/webhooks/555555555/infra-feed-secret-token-555';

const ALL_WEBHOOKS_ENV = {
  DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK,
  DISCORD_WEBHOOK_CI_ALERT: CI_WEBHOOK,
  DISCORD_WEBHOOK_BE_FEED: BE_WEBHOOK,
  DISCORD_WEBHOOK_AI_FEED: AI_WEBHOOK,
  DISCORD_WEBHOOK_INFRA_FEED: INFRA_WEBHOOK,
};

function createSilentLogger() {
  const logs = [];
  const warns = [];
  return {
    logs,
    warns,
    log: (...args) => logs.push(args.join(' ')),
    warn: (...args) => warns.push(args.join(' ')),
    error: (...args) => warns.push(args.join(' ')),
  };
}

function createMockResponse(status, body = '') {
  const textBody = typeof body === 'string' ? body : JSON.stringify(body);
  return {
    ok: status >= 200 && status < 300,
    status,
    headers: { get: () => null },
    text: async () => textBody,
    json: async () => (typeof body === 'string' ? JSON.parse(body || '{}') : body),
  };
}

test('classifyBackendDomains, resolveDomainWebhooks & extractServiceBadges: 도메인 분류·중복 URL 제거·배지 생성', () => {
  assert.deepEqual(classifyBackendDomains(['combination-service/app/main.py']), ['ai']);
  assert.deepEqual(classifyBackendDomains(['infra/main.tf', 'gateway/src/App.java']), ['infra']);
  assert.deepEqual(classifyBackendDomains(['order-service/src/Main.java']), ['be']);
  assert.deepEqual(classifyBackendDomains(['infra/main.tf', 'order-service/src/Main.java']), ['be', 'infra']);
  assert.deepEqual(classifyBackendDomains(['README.md']), ['be']);
  assert.deepEqual(classifyBackendDomains([]), ['be']);

  const deduped = resolveDomainWebhooks(['be', 'infra'], {
    DISCORD_WEBHOOK_BE_FEED: BE_WEBHOOK,
    DISCORD_WEBHOOK_INFRA_FEED: BE_WEBHOOK,
  });
  assert.equal(deduped.length, 1);
  assert.equal(deduped[0].domain, 'be');

  const multi = resolveDomainWebhooks(['infra', 'be', 'ai'], ALL_WEBHOOKS_ENV);
  assert.deepEqual(
    multi.map((t) => t.domain),
    ['be', 'ai', 'infra'],
  );

  assert.equal(extractServiceBadges(['order-service/src/Main.java']), '[BE order-service]');
  assert.equal(extractServiceBadges(['combination-service/app/main.py']), '[AI combination-service]');
  assert.equal(extractServiceBadges(['infra/main.tf', 'gateway/src/App.java']), '[Infra gateway, infra]');
  assert.equal(
    extractServiceBadges([
      'order-service/a.java',
      'gateway/b.yml',
      'catalog-service/c.java',
      'infra/d.tf',
      '.github/workflows/ci.yml',
    ]),
    '[BE/Infra .github, catalog-service, gateway 외 2개]',
  );
  assert.equal(extractServiceBadges(['README.md', 'build.gradle']), '[BE]');
});

test('isValidDiscordWebhookUrl: 허용 도메인만 통과하고 비정상 URL 차단', () => {
  assert.equal(isValidDiscordWebhookUrl(PR_WEBHOOK), true);
  assert.equal(isValidDiscordWebhookUrl(BE_WEBHOOK), true);
  assert.equal(isValidDiscordWebhookUrl(`${PR_WEBHOOK}?wait=true`), true);

  assert.equal(isValidDiscordWebhookUrl(''), false);
  assert.equal(isValidDiscordWebhookUrl('http://discord.com/api/webhooks/111/abc'), false);
  assert.equal(isValidDiscordWebhookUrl('https://evil.com/api/webhooks/111/abc'), false);
  assert.equal(isValidDiscordWebhookUrl('https://discord.com.evil.com/api/webhooks/111/abc'), false);
  assert.equal(isValidDiscordWebhookUrl('https://discord.com/api/webhooks/111'), false);
  assert.equal(isValidDiscordWebhookUrl('https://discord.com/api/webhooks/111/../other'), false);
});

test('sendDiscordEmbed: 누락·실패·네트워크 오류 시 예외 미발생 및 웹훅 URL/토큰 로그 마스킹', async () => {
  const logger = createSilentLogger();

  const missing = await sendDiscordEmbed({ webhookUrl: '', embeds: [{ title: 'test' }], logger });
  assert.equal(missing.sent, false);
  assert.equal(missing.reason, 'missing_webhook_url');

  const invalid = await sendDiscordEmbed({
    webhookUrl: 'https://evil.example/secret-leak-token',
    embeds: [{ title: 'test' }],
    logger,
  });
  assert.equal(invalid.sent, false);
  assert.equal(invalid.reason, 'invalid_webhook_url');
  assert.equal(logger.warns.some((w) => w.includes('secret-leak-token')), false);

  const httpFail = await sendDiscordEmbed({
    webhookUrl: PR_WEBHOOK,
    embeds: [{ title: 'test' }],
    fetchImpl: async () => createMockResponse(500, `failed for ${PR_WEBHOOK} token pr-review-secret-token-abc`),
    logger,
  });
  assert.equal(httpFail.sent, false);
  assert.equal(httpFail.reason, 'http_error');
  assert.equal(logger.warns.some((w) => w.includes('pr-review-secret-token-abc')), false);
  assert.equal(logger.warns.some((w) => w.includes('[REDACTED]')), true);

  const netFail = await sendDiscordEmbed({
    webhookUrl: CI_WEBHOOK,
    embeds: [{ title: 'test' }],
    fetchImpl: async () => {
      throw new Error(`ECONNRESET ${CI_WEBHOOK}`);
    },
    logger,
  });
  assert.equal(netFail.sent, false);
  assert.equal(netFail.reason, 'network_error');
  assert.equal(logger.warns.some((w) => w.includes('ci-alert-secret-token-xyz')), false);
});

test('sendDiscordEmbed: allowed_mentions 차단, Embed 길이 상한 및 출력 위생(AI 표시·로봇 이모지·엠 대시·모델명 0건)', async () => {
  const captured = [];
  const coAttr = ['Co', 'Authored', 'By'].join('-');
  const genWith = ['Generated', 'with'].join(' ');
  const dirtyText = `핵심 요약 \u2014 ${coAttr}: test\n${genWith} tool \u{1F916} deepseek-v4.1-flash-1214-free glm-5.3:free`;

  const res = await sendDiscordEmbed({
    webhookUrl: PR_WEBHOOK,
    username: `봇 \u{1F916} ${genWith}`,
    embeds: [
      {
        title: `${'가'.repeat(300)} ${dirtyText}`,
        description: `${dirtyText} ${'나'.repeat(4200)}`,
        fields: [{ name: '필드', value: `${dirtyText} ${'다'.repeat(1200)}`, inline: false }],
      },
    ],
    fetchImpl: async (_url, init) => {
      captured.push(JSON.parse(init.body));
      return createMockResponse(204, '');
    },
    logger: createSilentLogger(),
  });

  assert.equal(res.sent, true);
  assert.deepEqual(captured[0].allowed_mentions, { parse: [] });
  const embed = captured[0].embeds[0];
  assert.ok(embed.title.length <= 256);
  assert.ok(embed.description.length <= 4096);
  assert.ok(embed.fields[0].value.length <= 1024);

  const serialized = JSON.stringify(captured[0]);
  assert.equal(serialized.includes(coAttr), false);
  assert.equal(serialized.includes(genWith), false);
  assert.equal(serialized.includes('\u{1F916}'), false);
  assert.equal(serialized.includes('\u2014'), false);
  assert.equal(serialized.includes('deepseek-v4.1-flash-1214-free'), false);
  assert.equal(serialized.includes('glm-5.3'), false);
});

test('buildReviewDiscordPayload & notifyDiscordReview: AI 파트 라우팅, Critical 시 CI_ALERT 이중 발송, 파트 미설정 시 PR_REVIEW 폴백', async () => {
  const okPayload = buildReviewDiscordPayload({
    serviceBadges: '[BE order-service]',
    prNumber: 42,
    prTitle: 'feat: 주문 생성 API 구현',
    prUrl: 'https://github.com/org/backend/pull/42',
    author: 'dev1',
    score: 9,
    risk: '낮음',
    verdict: '머지 가능',
    reviewedFileCount: 3,
    findings: [],
    summary: '트랜잭션 경계와 입력 검증이 깔끔합니다.',
  });
  assert.equal(okPayload.embeds[0].color, DISCORD_COLORS.GREEN);
  assert.equal(okPayload.embeds[0].title, '[BE order-service] PR #42 코드 리뷰 완료');
  assert.equal(okPayload.embeds[0].fields.find((f) => f.name === '지적 사항').value, 'Critical 0, Major 0');

  const aiSent = [];
  const aiCritical = await notifyDiscordReview({
    env: ALL_WEBHOOKS_ENV,
    fetchImpl: async (url, init) => {
      aiSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger: createSilentLogger(),
    filePaths: ['combination-service/app/recommender.py'],
    serviceBadges: '[AI combination-service]',
    prNumber: 44,
    prTitle: 'feat: 조합 추천 프롬프트 변경',
    prUrl: 'https://github.com/org/backend/pull/44',
    author: 'aidev',
    score: 3,
    risk: '높음',
    verdict: '필수 수정 필요',
    reviewedFileCount: 2,
    findings: [
      { severity: 'Critical', title: '외부 API 타임아웃 누락' },
      { severity: 'Major', title: '예외 처리 누락' },
      { severity: 'Major', title: '환경변수 검증 누락' },
      { severity: 'Major', title: '로깅 민감정보 노출' },
    ],
    summary: '필수 수정이 필요한 결함이 있습니다.',
  });

  assert.equal(aiCritical.partFeeds.ai.sent, true);
  assert.equal(aiCritical.ciAlert.sent, true);
  assert.deepEqual(aiCritical.channels, ['ai_feed', 'ci_alert']);
  assert.equal(aiSent.length, 2);
  assert.equal(aiSent[0].url, AI_WEBHOOK);
  assert.equal(aiSent[1].url, CI_WEBHOOK);
  assert.equal(aiSent.some((r) => r.url === BE_WEBHOOK || r.url === PR_WEBHOOK), false);
  assert.deepEqual(aiSent[0].body.allowed_mentions, { parse: [] });
  assert.equal(aiSent[0].body.embeds[0].color, DISCORD_COLORS.RED);
  assert.equal(aiSent[0].body.embeds[0].title, '[AI combination-service] PR #44 코드 리뷰 완료');
  const findingsField = aiSent[0].body.embeds[0].fields.find((f) => f.name === '주요 지적');
  assert.ok(findingsField.value.includes('- **[Critical]** 외부 API 타임아웃 누락'));
  assert.ok(findingsField.value.includes('외 1건'));

  const fallbackSent = [];
  const fallbackRes = await notifyDiscordReview({
    env: { DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK },
    fetchImpl: async (url, init) => {
      fallbackSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger: createSilentLogger(),
    filePaths: ['order-service/src/Order.java'],
    prNumber: 45,
    prTitle: 'fix: 주문 상태 수정',
    author: 'dev2',
    score: 7,
    risk: '보통',
    verdict: '수정 후 머지 권장',
    reviewedFileCount: 1,
    findings: [{ severity: 'Major', title: '상태 전이 검증 누락' }],
    summary: '보완이 필요합니다.',
  });
  assert.equal(fallbackRes.prReview.sent, true);
  assert.deepEqual(fallbackRes.channels, ['pr_review']);
  assert.equal(fallbackSent.length, 1);
  assert.equal(fallbackSent[0].url, PR_WEBHOOK);
  assert.equal(fallbackSent[0].body.embeds[0].color, DISCORD_COLORS.YELLOW);
});

test('handleDiscordEvent(pull_request): AI 단독 PR(AI_FEED+Flow), BE+Infra 혼합 PR(BE+Infra+Flow), Draft/미머지 무시', async () => {
  const logger = createSilentLogger();
  const baseEnv = {
    ...ALL_WEBHOOKS_ENV,
    GITHUB_TOKEN: 'ghs_test_token',
    GITHUB_REPOSITORY: 'org/backend',
  };

  const draftRes = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'opened',
      pull_request: { number: 10, draft: true, title: 'WIP', user: { login: 'dev1' } },
    },
    env: baseEnv,
    fetchImpl: async () => {
      throw new Error('should not call fetch for draft');
    },
    logger,
  });
  assert.equal(draftRes.status, 'skipped');
  assert.equal(draftRes.reason, 'draft_pr');

  const closedUnmerged = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'closed',
      pull_request: { number: 11, merged: false, title: 'abandoned' },
    },
    env: baseEnv,
    fetchImpl: async () => {
      throw new Error('should not call fetch for unmerged close');
    },
    logger,
  });
  assert.equal(closedUnmerged.status, 'skipped');
  assert.equal(closedUnmerged.reason, 'closed_without_merge');

  const aiSent = [];
  const aiOpenRes = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'opened',
      pull_request: {
        number: 12,
        draft: false,
        title: 'feat: 조합 추천 프롬프트 튜닝',
        html_url: 'https://github.com/org/backend/pull/12',
        user: { login: 'aidev' },
        base: { ref: 'develop' },
        head: { ref: 'feat/ai-combo' },
        additions: 120,
        deletions: 15,
        changed_files: 1,
        requested_reviewers: [{ login: 'rev1' }],
      },
    },
    env: baseEnv,
    fetchImpl: async (url, init) => {
      if (url.includes('/pulls/12/files')) {
        return createMockResponse(200, [{ filename: 'combination-service/app/recommender.py' }]);
      }
      aiSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(aiOpenRes.status, 'sent');
  assert.deepEqual(aiOpenRes.channels, ['ai_feed', 'pr_review']);
  assert.equal(aiSent.length, 2);
  assert.equal(aiSent[0].url, AI_WEBHOOK);
  assert.equal(aiSent[1].url, PR_WEBHOOK);
  assert.equal(aiSent.some((s) => s.url === BE_WEBHOOK || s.url === INFRA_WEBHOOK), false);
  assert.equal(aiSent[0].body.embeds[0].title, '[AI combination-service] PR #12 오픈');
  assert.equal(aiSent[1].body.embeds[0].title, '[AI combination-service] PR #12 오픈');
  assert.equal(aiSent[0].body.embeds[0].color, DISCORD_COLORS.BLUE);

  const mixedSent = [];
  const mixedMergeRes = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'closed',
      pull_request: {
        number: 13,
        merged: true,
        title: 'feat: 주문 서비스 및 Terraform 구성 반영',
        html_url: 'https://github.com/org/backend/pull/13',
        user: { login: 'dev2' },
        base: { ref: 'develop' },
        head: { ref: 'feat/order-infra' },
        additions: 80,
        deletions: 10,
        changed_files: 2,
      },
    },
    env: baseEnv,
    fetchImpl: async (url, init) => {
      if (url.includes('/pulls/13/files')) {
        return createMockResponse(200, [
          { filename: 'order-service/src/OrderService.java' },
          { filename: 'infra/terraform/ecs.tf' },
        ]);
      }
      mixedSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(mixedMergeRes.status, 'sent');
  assert.deepEqual(mixedMergeRes.channels, ['be_feed', 'infra_feed', 'pr_review']);
  assert.equal(mixedSent.length, 3);
  assert.equal(mixedSent[0].url, BE_WEBHOOK);
  assert.equal(mixedSent[1].url, INFRA_WEBHOOK);
  assert.equal(mixedSent[2].url, PR_WEBHOOK);
  assert.equal(mixedSent.some((s) => s.url === AI_WEBHOOK), false);
  assert.equal(mixedSent[0].body.embeds[0].title, '[BE order-service] PR #13 머지 완료');
  assert.equal(mixedSent[1].body.embeds[0].title, '[Infra infra] PR #13 머지 완료');
  assert.equal(mixedSent[2].body.embeds[0].title, '[BE/Infra infra, order-service] PR #13 머지 완료');
  assert.equal(mixedSent[2].body.embeds[0].color, DISCORD_COLORS.PURPLE);
});

test('handleDiscordEvent(pull_request_review): Bot/commented 무시, 파트별 라우팅 및 파일 조회 실패 시 BE 폴백', async () => {
  const logger = createSilentLogger();
  const env = {
    ...ALL_WEBHOOKS_ENV,
    GITHUB_TOKEN: 'ghs_test_token',
    GITHUB_REPOSITORY: 'org/backend',
  };

  const botRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: { state: 'approved', user: { login: 'github-actions[bot]', type: 'Bot' } },
      pull_request: { number: 20, title: 'PR' },
    },
    env,
    fetchImpl: async () => {
      throw new Error('bot review must not trigger webhook');
    },
    logger,
  });
  assert.equal(botRes.status, 'skipped');
  assert.equal(botRes.reason, 'bot_review_ignored');

  const commentRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: { state: 'commented', user: { login: 'dev2', type: 'User' } },
      pull_request: { number: 20, title: 'PR' },
    },
    env,
    fetchImpl: async () => {
      throw new Error('commented review must not trigger webhook');
    },
    logger,
  });
  assert.equal(commentRes.status, 'skipped');
  assert.equal(commentRes.reason, 'ignored_review_state');

  const aiSent = [];
  const approveRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: {
        state: 'approved',
        body: '프롬프트 구조가 깔끔합니다.',
        html_url: 'https://github.com/org/backend/pull/20#pullrequestreview-1',
        user: { login: 'reviewer1', type: 'User' },
      },
      pull_request: { number: 20, title: 'feat: 조합 추천 엔진', user: { login: 'aidev' } },
    },
    env,
    fetchImpl: async (url, init) => {
      if (url.includes('/pulls/20/files')) {
        return createMockResponse(200, [{ filename: 'combination-service/app/engine.py' }]);
      }
      aiSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(approveRes.status, 'sent');
  assert.deepEqual(approveRes.channels, ['ai_feed']);
  assert.equal(aiSent.length, 1);
  assert.equal(aiSent[0].url, AI_WEBHOOK);
  assert.deepEqual(aiSent[0].body.allowed_mentions, { parse: [] });
  assert.equal(aiSent[0].body.embeds[0].color, DISCORD_COLORS.GREEN);
  assert.equal(aiSent[0].body.embeds[0].title, '[AI combination-service] PR #20 리뷰 승인');

  const fallbackSent = [];
  const changeReqRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: {
        state: 'changes_requested',
        body: '예외 처리를 추가해 주세요.',
        html_url: 'https://github.com/org/backend/pull/21#pullrequestreview-2',
        user: { login: 'reviewer2', type: 'User' },
      },
      pull_request: { number: 21, title: 'feat: 장바구니 조회', user: { login: 'author1' } },
    },
    env,
    fetchImpl: async (url, init) => {
      if (url.includes('/pulls/21/files')) return createMockResponse(500, 'github error');
      fallbackSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(changeReqRes.status, 'sent');
  assert.deepEqual(changeReqRes.channels, ['be_feed']);
  assert.equal(fallbackSent.length, 1);
  assert.equal(fallbackSent[0].url, BE_WEBHOOK);
  assert.equal(fallbackSent[0].body.embeds[0].color, DISCORD_COLORS.ORANGE);
  assert.equal(fallbackSent[0].body.embeds[0].title, '[BE] PR #21 수정 요청');
});

test('handleDiscordEvent(push): feature/* 무시, combination-service 단독 AI_FEED, infra+order 혼합 BE+INFRA 동시 발송', async () => {
  const logger = createSilentLogger();

  const featRes = await handleDiscordEvent({
    eventName: 'push',
    payload: { ref: 'refs/heads/feature/wip', commits: [] },
    env: ALL_WEBHOOKS_ENV,
    fetchImpl: async () => {
      throw new Error('feature branch push must be ignored');
    },
    logger,
  });
  assert.equal(featRes.status, 'skipped');
  assert.equal(featRes.reason, 'ignored_branch');

  const aiSent = [];
  const aiRes = await handleDiscordEvent({
    eventName: 'push',
    payload: {
      ref: 'refs/heads/develop',
      pusher: { name: 'aidev' },
      compare: 'https://github.com/org/backend/compare/111...222',
      commits: [
        {
          id: 'aaa11110000',
          message: 'feat: LLM 조합 파이프라인 개선',
          url: 'https://github.com/org/backend/commit/aaa1111',
          added: ['combination-service/app/pipeline.py'],
          modified: [],
          removed: [],
        },
      ],
    },
    env: ALL_WEBHOOKS_ENV,
    fetchImpl: async (url, init) => {
      aiSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(aiRes.status, 'sent');
  assert.deepEqual(aiRes.channels, ['ai_feed']);
  assert.equal(aiSent.length, 1);
  assert.equal(aiSent[0].url, AI_WEBHOOK);
  assert.deepEqual(aiSent[0].body.allowed_mentions, { parse: [] });
  assert.equal(aiSent[0].body.embeds[0].title, '[AI combination-service] develop 브랜치 푸시 (1건)');

  const mixedSent = [];
  const commits = Array.from({ length: 6 }, (_, idx) => ({
    id: `abcdef${idx}00000`,
    message: `feat: commit ${idx + 1}\ndetail line`,
    url: `https://github.com/org/backend/commit/abcdef${idx}`,
    added: idx === 0 ? ['infra/terraform/main.tf'] : [],
    modified: idx === 1 ? ['order-service/src/Order.java'] : [],
    removed: [],
  }));

  const mixedRes = await handleDiscordEvent({
    eventName: 'push',
    payload: {
      ref: 'refs/heads/develop',
      pusher: { name: 'dev1' },
      compare: 'https://github.com/org/backend/compare/333...444',
      commits,
    },
    env: ALL_WEBHOOKS_ENV,
    fetchImpl: async (url, init) => {
      mixedSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });

  assert.equal(mixedRes.status, 'sent');
  assert.deepEqual(mixedRes.channels, ['be_feed', 'infra_feed']);
  assert.equal(mixedSent.length, 2);
  assert.equal(mixedSent[0].url, BE_WEBHOOK);
  assert.equal(mixedSent[1].url, INFRA_WEBHOOK);
  assert.equal(mixedSent.some((s) => s.url === AI_WEBHOOK), false);
  assert.equal(mixedSent[0].body.embeds[0].title, '[BE order-service] develop 브랜치 푸시 (6건)');
  assert.equal(mixedSent[1].body.embeds[0].title, '[Infra infra] develop 브랜치 푸시 (6건)');
  assert.ok(mixedSent[0].body.embeds[0].fields.find((f) => f.name === '주요 커밋').value.includes('외 1건'));
});

test('handleDiscordEvent(workflow_run): CI 실패 CI_ALERT 배지 및 pr-rules 실패 파트 채널(기본 BE_FEED) 라우팅', async () => {
  const logger = createSilentLogger();
  const env = {
    ...ALL_WEBHOOKS_ENV,
    GITHUB_TOKEN: 'ghs_test_token',
    GITHUB_REPOSITORY: 'org/backend',
  };

  const okRes = await handleDiscordEvent({
    eventName: 'workflow_run',
    payload: { action: 'completed', workflow_run: { name: 'backend-ci', conclusion: 'success' } },
    env,
    fetchImpl: async () => {
      throw new Error('success workflow_run must be ignored');
    },
    logger,
  });
  assert.equal(okRes.status, 'skipped');
  assert.equal(okRes.reason, 'not_failure');

  const selfRes = await handleDiscordEvent({
    eventName: 'workflow_run',
    payload: {
      action: 'completed',
      workflow_run: { name: 'discord-notify', path: '.github/workflows/discord-notify.yml', conclusion: 'failure' },
    },
    env,
    fetchImpl: async () => {
      throw new Error('self workflow failure must be ignored');
    },
    logger,
  });
  assert.equal(selfRes.status, 'skipped');
  assert.equal(selfRes.reason, 'self_workflow_ignored');

  const ciCases = [
    { name: 'ai-ci', expectedTitle: '[AI] ai-ci 실행 실패' },
    { name: 'infra-validate', expectedTitle: '[Infra] infra-validate 실행 실패' },
    { name: 'deploy', expectedTitle: '[Infra] deploy 실행 실패' },
    { name: 'backend-ci', expectedTitle: '[BE] backend-ci 실행 실패' },
  ];

  for (const tc of ciCases) {
    const sent = [];
    const res = await handleDiscordEvent({
      eventName: 'workflow_run',
      payload: {
        action: 'completed',
        workflow_run: {
          name: tc.name,
          conclusion: 'failure',
          head_branch: 'develop',
          display_title: `${tc.name} run`,
          html_url: `https://github.com/org/backend/actions/runs/${tc.name}`,
          triggering_actor: { login: 'dev1' },
        },
      },
      env,
      fetchImpl: async (url, init) => {
        sent.push({ url, body: JSON.parse(init.body) });
        return createMockResponse(204, '');
      },
      logger,
    });
    assert.equal(res.status, 'sent');
    assert.equal(sent.length, 1);
    assert.equal(sent[0].url, CI_WEBHOOK);
    assert.deepEqual(sent[0].body.allowed_mentions, { parse: [] });
    assert.equal(sent[0].body.embeds[0].title, tc.expectedTitle);
    assert.equal(sent[0].body.embeds[0].color, DISCORD_COLORS.RED);
  }

  const prRulesSent = [];
  const prRulesRes = await handleDiscordEvent({
    eventName: 'workflow_run',
    payload: {
      action: 'completed',
      workflow_run: {
        name: 'pr-rules',
        conclusion: 'failure',
        head_branch: 'feat/test',
        display_title: 'PR title check',
        html_url: 'https://github.com/org/backend/actions/runs/pr-rules',
        triggering_actor: { login: 'dev1' },
        pull_requests: [],
      },
    },
    env,
    fetchImpl: async (url, init) => {
      prRulesSent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(prRulesRes.status, 'sent');
  assert.deepEqual(prRulesRes.channels, ['be_feed']);
  assert.equal(prRulesSent.length, 1);
  assert.equal(prRulesSent[0].url, BE_WEBHOOK);
  assert.equal(prRulesSent[0].body.embeds[0].title, '[BE] pr-rules 규칙 검사 안내');
  assert.equal(prRulesSent[0].body.embeds[0].color, DISCORD_COLORS.ORANGE);
});

test('runCodeReview 연동: 변경 파일 경로 기반 파트 채널(BE_FEED) 발송 및 웹훅 실패 시 리뷰 정상 완료 유지', async () => {
  const discordCalls = [];
  const fetchImpl = async (url, init = {}) => {
    if (url === BE_WEBHOOK) {
      discordCalls.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(500, 'discord unavailable');
    }
    if (url.endsWith('/pulls/77')) {
      return createMockResponse(200, {
        number: 77,
        title: 'feat: 주문 조회 개선',
        body: '',
        html_url: 'https://github.com/org/backend/pull/77',
        user: { login: 'dev1' },
        head: { sha: 'abc1234567890' },
      });
    }
    if (url.includes('/issues/77/comments') && (!init.method || init.method === 'GET')) {
      return createMockResponse(200, []);
    }
    if (url.includes('/pulls/77/comments')) {
      return createMockResponse(200, []);
    }
    if (url.includes('/pulls/77/files')) {
      return createMockResponse(200, [
        {
          filename: 'order-service/src/OrderController.java',
          status: 'modified',
          patch: '@@ -1,2 +1,3 @@\n class OrderController {\n+  int count() { return 1; }\n }',
        },
      ]);
    }
    if (url.includes('/issues/77/comments') && init.method === 'POST') {
      return createMockResponse(201, { id: 9001 });
    }
    if (url.includes('api.orcarouter.ai')) {
      return createMockResponse(200, {
        choices: [
          {
            message: {
              content: JSON.stringify({
                summary: '주문 조회 메서드가 간결하게 추가되었습니다.',
                score: 9,
                risk: '낮음',
                verdict: '머지 가능',
                highlights: ['간결한 구현'],
                walkthrough: [{ path: 'order-service/src/OrderController.java', summary: 'count 메서드 추가' }],
                findings: [],
              }),
            },
          },
        ],
      });
    }
    return createMockResponse(200, []);
  };

  const result = await runCodeReview({
    env: {
      GITHUB_TOKEN: 'ghs_test',
      GITHUB_REPOSITORY: 'org/backend',
      PR_NUMBER: '77',
      ORCAROUTER_API_KEY: 'orca_test_key',
      ...ALL_WEBHOOKS_ENV,
    },
    fetchImpl,
    sleepImpl: async () => {},
    logger: createSilentLogger(),
    useLocalCheckout: false,
  });

  assert.equal(result.status, 'completed');
  assert.equal(discordCalls.length, 1);
  assert.equal(discordCalls[0].url, BE_WEBHOOK);
  assert.deepEqual(discordCalls[0].body.allowed_mentions, { parse: [] });
  assert.equal(discordCalls[0].body.embeds[0].title, '[BE order-service] PR #77 코드 리뷰 완료');
  assert.equal(discordCalls[0].body.embeds[0].color, DISCORD_COLORS.GREEN);
});
