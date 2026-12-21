import test from 'node:test';
import assert from 'node:assert/strict';

import {
  DISCORD_COLORS,
  buildReviewDiscordPayload,
  classifyBackendDomains,
  extractServiceBadges,
  isValidDiscordWebhookUrl,
  notifyDiscordReview,
  sendDiscordEmbed,
} from './review/discord.mjs';
import { handleDiscordEvent } from './discord-notify.mjs';
import { runCodeReview } from './code-review.mjs';

const PR_WEBHOOK = 'https://discord.com/api/webhooks/111111111/pr-review-secret-token-abc';
const CI_WEBHOOK = 'https://discord.com/api/webhooks/222222222/ci-alert-secret-token-xyz';
const BE_WEBHOOK = 'https://discordapp.com/api/webhooks/333333333/be-feed-secret-token-999';
const AI_WEBHOOK = 'https://discord.com/api/webhooks/444444444/ai-feed-secret-token-444';
const INFRA_WEBHOOK = 'https://discord.com/api/webhooks/555555555/infra-feed-secret-token-555';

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

test('classifyBackendDomains & extractServiceBadges: 도메인 분류 및 공백/쉼표 배지 생성', () => {
  assert.deepEqual(classifyBackendDomains(['combination-service/app/main.py']), ['ai']);
  assert.deepEqual(classifyBackendDomains(['infra/main.tf', 'gateway/src/App.java']), ['infra']);
  assert.deepEqual(classifyBackendDomains(['order-service/src/Main.java']), ['be']);
  assert.deepEqual(classifyBackendDomains(['infra/main.tf', 'order-service/src/Main.java']), ['be', 'infra']);
  assert.deepEqual(classifyBackendDomains(['README.md']), ['be']);
  assert.deepEqual(classifyBackendDomains([]), ['be']);

  assert.equal(extractServiceBadges(['order-service/src/Main.java']), '[BE order-service]');
  assert.equal(extractServiceBadges(['combination-service/app/main.py']), '[AI combination-service]');
  assert.equal(extractServiceBadges(['infra/main.tf', 'gateway/src/App.java']), '[Infra gateway, infra]');
  assert.equal(
    extractServiceBadges([
      'gateway/src/App.java',
      'identity-service/src/Auth.java',
      './gateway/application.yml',
    ]),
    '[BE/Infra gateway, identity-service]',
  );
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
  assert.equal(extractServiceBadges([]), '[BE]');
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

  const missing = await sendDiscordEmbed({
    webhookUrl: '',
    embeds: [{ title: 'test' }],
    logger,
  });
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
  assert.equal(httpFail.status, 500);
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
  assert.equal(captured.length, 1);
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

test('buildReviewDiscordPayload & notifyDiscordReview: 색상·배지·쉼표 구분 지적 사항·Critical 시 CI_ALERT 이중 발송', async () => {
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
  assert.equal(okPayload.embeds[0].url, 'https://github.com/org/backend/pull/42');
  assert.ok(okPayload.embeds[0].description.length <= 300);
  const countField = okPayload.embeds[0].fields.find((f) => f.name === '지적 사항');
  assert.equal(countField.value, 'Critical 0, Major 0');

  const majorPayload = buildReviewDiscordPayload({
    serviceBadges: ['gateway'],
    prNumber: 43,
    prTitle: 'fix: 라우팅 타임아웃 조정',
    prUrl: 'https://github.com/org/backend/pull/43',
    author: 'dev2',
    score: 7,
    risk: '보통',
    verdict: '수정 후 머지 권장',
    reviewedFileCount: 2,
    findings: [{ severity: 'Major', title: '재시도 백오프 누락' }],
    summary: '타임아웃 설정은 적절하나 재시도 정책 보완이 필요합니다.',
  });
  assert.equal(majorPayload.embeds[0].color, DISCORD_COLORS.YELLOW);
  assert.equal(majorPayload.embeds[0].title, '[Infra gateway] PR #43 코드 리뷰 완료');

  const sentRequests = [];
  const criticalResult = await notifyDiscordReview({
    env: {
      DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK,
      DISCORD_WEBHOOK_CI_ALERT: CI_WEBHOOK,
    },
    fetchImpl: async (url, init) => {
      sentRequests.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger: createSilentLogger(),
    serviceBadges: '[BE identity-service]',
    prNumber: 44,
    prTitle: 'feat: 토큰 검증 필터 추가',
    prUrl: 'https://github.com/org/backend/pull/44',
    author: 'dev3',
    score: 3,
    risk: '높음',
    verdict: '필수 수정 필요',
    reviewedFileCount: 4,
    findings: [
      { severity: 'Critical', title: 'JWT 서명 검증 누락' },
      { severity: 'Major', title: '만료 시간 체크 누락' },
      { severity: 'Major', title: '예외 응답 정보 노출' },
      { severity: 'Major', title: '로그에 토큰 평문 출력' },
    ],
    summary: '보안 결함이 발견되어 머지 전 필수 수정이 필요합니다.',
  });

  assert.equal(criticalResult.prReview.sent, true);
  assert.equal(criticalResult.ciAlert.sent, true);
  assert.equal(sentRequests.length, 2);
  assert.equal(sentRequests[0].url, PR_WEBHOOK);
  assert.equal(sentRequests[1].url, CI_WEBHOOK);
  assert.deepEqual(sentRequests[0].body.allowed_mentions, { parse: [] });
  assert.deepEqual(sentRequests[1].body.allowed_mentions, { parse: [] });
  assert.equal(sentRequests[0].body.embeds[0].color, DISCORD_COLORS.RED);
  assert.equal(sentRequests[1].body.embeds[0].color, DISCORD_COLORS.RED);
  const findingsField = sentRequests[0].body.embeds[0].fields.find((f) => f.name === '주요 지적');
  assert.ok(findingsField.value.includes('- **[Critical]** JWT 서명 검증 누락'));
  assert.ok(findingsField.value.includes('외 1건'));
});

test('handleDiscordEvent(pull_request): Draft 무시, 오픈/머지 배지 1건 전송, 파일 조회 실패 시 [BE] 폴백', async () => {
  const logger = createSilentLogger();
  const baseEnv = {
    DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK,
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

  const openCalls = [];
  const openRes = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'opened',
      pull_request: {
        number: 12,
        draft: false,
        title: 'feat: 조합 추천 프롬프트 튜닝',
        html_url: 'https://github.com/org/backend/pull/12',
        user: { login: 'dev1' },
        base: { ref: 'develop' },
        head: { ref: 'feat/ai-combo' },
        additions: 120,
        deletions: 15,
        changed_files: 1,
        requested_reviewers: [{ login: 'rev1' }, { login: 'rev2' }],
      },
    },
    env: baseEnv,
    fetchImpl: async (url, init) => {
      openCalls.push({ url, init });
      if (url.includes('/pulls/12/files')) {
        return createMockResponse(200, [{ filename: 'combination-service/app/recommender.py' }]);
      }
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(openRes.status, 'sent');
  assert.equal(openRes.badge, '[AI combination-service]');
  assert.equal(openCalls.length, 2);
  const openBody = JSON.parse(openCalls[1].init.body);
  assert.deepEqual(openBody.allowed_mentions, { parse: [] });
  assert.equal(openBody.embeds[0].color, DISCORD_COLORS.BLUE);
  assert.equal(openBody.embeds[0].title, '[AI combination-service] PR #12 오픈');
  assert.ok(openBody.embeds[0].fields.some((f) => f.name === '요청 리뷰어' && f.value.includes('@rev1')));

  const mergeCalls = [];
  const mergeRes = await handleDiscordEvent({
    eventName: 'pull_request',
    payload: {
      action: 'closed',
      pull_request: {
        number: 13,
        merged: true,
        title: 'feat: 배포 반영',
        html_url: 'https://github.com/org/backend/pull/13',
        user: { login: 'dev2' },
        base: { ref: 'main' },
        head: { ref: 'develop' },
        additions: 50,
        deletions: 5,
        changed_files: 1,
      },
    },
    env: baseEnv,
    fetchImpl: async (url, init) => {
      mergeCalls.push({ url, init });
      if (url.includes('/pulls/13/files')) return createMockResponse(500, 'err');
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(mergeRes.status, 'sent');
  assert.equal(mergeRes.badge, '[BE]');
  const mergeEmbed = JSON.parse(mergeCalls[1].init.body).embeds[0];
  assert.equal(mergeEmbed.color, DISCORD_COLORS.PURPLE);
  assert.equal(mergeEmbed.title, '[BE] PR #13 머지 완료');
});

test('handleDiscordEvent(pull_request_review): Bot 무시, commented 무시, approved/changes_requested 전송', async () => {
  const logger = createSilentLogger();
  const env = { DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK };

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

  const sent = [];
  const approveRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: {
        state: 'approved',
        body: 'LGTM입니다.',
        html_url: 'https://github.com/org/backend/pull/20#pullrequestreview-1',
        user: { login: 'reviewer1', type: 'User' },
      },
      pull_request: { number: 20, title: 'feat: 장바구니 조회', user: { login: 'author1' } },
    },
    env,
    fetchImpl: async (url, init) => {
      sent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(approveRes.status, 'sent');
  assert.equal(sent[0].url, PR_WEBHOOK);
  assert.deepEqual(sent[0].body.allowed_mentions, { parse: [] });
  assert.equal(sent[0].body.embeds[0].color, DISCORD_COLORS.GREEN);

  const changeReqRes = await handleDiscordEvent({
    eventName: 'pull_request_review',
    payload: {
      action: 'submitted',
      review: {
        state: 'changes_requested',
        body: '예외 처리를 추가해 주세요.',
        html_url: 'https://github.com/org/backend/pull/20#pullrequestreview-2',
        user: { login: 'reviewer2', type: 'User' },
      },
      pull_request: { number: 20, title: 'feat: 장바구니 조회', user: { login: 'author1' } },
    },
    env,
    fetchImpl: async (url, init) => {
      sent.push({ url, body: JSON.parse(init.body) });
      return createMockResponse(204, '');
    },
    logger,
  });
  assert.equal(changeReqRes.status, 'sent');
  assert.equal(sent[1].body.embeds[0].color, DISCORD_COLORS.ORANGE);
});

test('handleDiscordEvent(push): feature/* 무시, combination-service 단독 AI_FEED, infra+order 혼합 BE+INFRA 동시 발송', async () => {
  const logger = createSilentLogger();
  const env = {
    DISCORD_WEBHOOK_BE_FEED: BE_WEBHOOK,
    DISCORD_WEBHOOK_AI_FEED: AI_WEBHOOK,
    DISCORD_WEBHOOK_INFRA_FEED: INFRA_WEBHOOK,
  };

  const featRes = await handleDiscordEvent({
    eventName: 'push',
    payload: { ref: 'refs/heads/feature/wip', commits: [] },
    env,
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
    env,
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
    env,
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
  const commitsField = mixedSent[0].body.embeds[0].fields.find((f) => f.name === '주요 커밋');
  assert.ok(commitsField.value.includes('외 1건'));
});

test('handleDiscordEvent(workflow_run): 도메인별 실패 배지(CI_ALERT) 및 pr-rules 실패 PR_REVIEW 라우팅', async () => {
  const logger = createSilentLogger();
  const env = {
    DISCORD_WEBHOOK_CI_ALERT: CI_WEBHOOK,
    DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK,
  };

  const okRes = await handleDiscordEvent({
    eventName: 'workflow_run',
    payload: {
      action: 'completed',
      workflow_run: { name: 'backend-ci', conclusion: 'success' },
    },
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

  const cases = [
    { name: 'ai-ci', expectedUrl: CI_WEBHOOK, expectedTitle: '[AI] ai-ci 실행 실패', expectedColor: DISCORD_COLORS.RED },
    { name: 'infra-validate', expectedUrl: CI_WEBHOOK, expectedTitle: '[Infra] infra-validate 실행 실패', expectedColor: DISCORD_COLORS.RED },
    { name: 'deploy', expectedUrl: CI_WEBHOOK, expectedTitle: '[Infra] deploy 실행 실패', expectedColor: DISCORD_COLORS.RED },
    { name: 'backend-ci', expectedUrl: CI_WEBHOOK, expectedTitle: '[BE] backend-ci 실행 실패', expectedColor: DISCORD_COLORS.RED },
    { name: 'pr-rules', expectedUrl: PR_WEBHOOK, expectedTitle: '[BE] pr-rules 규칙 검사 안내', expectedColor: DISCORD_COLORS.ORANGE },
  ];

  for (const tc of cases) {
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
    assert.equal(sent[0].url, tc.expectedUrl);
    assert.deepEqual(sent[0].body.allowed_mentions, { parse: [] });
    assert.equal(sent[0].body.embeds[0].title, tc.expectedTitle);
    assert.equal(sent[0].body.embeds[0].color, tc.expectedColor);
    const logField = sent[0].body.embeds[0].fields.find((f) => f.name === '실패 로그');
    assert.ok(logField.value.includes(`https://github.com/org/backend/actions/runs/${tc.name}`));
  }
});

test('runCodeReview 연동: 요약 등록 후 Discord 알림 전송 및 웹훅 실패 시 리뷰 정상 완료 유지', async () => {
  const discordCalls = [];
  const fetchImpl = async (url, init = {}) => {
    if (url === PR_WEBHOOK) {
      discordCalls.push(JSON.parse(init.body));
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
      DISCORD_WEBHOOK_PR_REVIEW: PR_WEBHOOK,
    },
    fetchImpl,
    sleepImpl: async () => {},
    logger: createSilentLogger(),
    useLocalCheckout: false,
  });

  assert.equal(result.status, 'completed');
  assert.equal(discordCalls.length, 1);
  assert.deepEqual(discordCalls[0].allowed_mentions, { parse: [] });
  assert.equal(discordCalls[0].embeds[0].title, '[BE order-service] PR #77 코드 리뷰 완료');
  assert.equal(discordCalls[0].embeds[0].color, DISCORD_COLORS.GREEN);
});
