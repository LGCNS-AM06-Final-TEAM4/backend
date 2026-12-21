import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import { ORCAROUTER_API_URL, REPLY_MARKER } from './review/shared.mjs';
import {
  MEMORY_ISSUE_TITLE,
  MEMORY_LABEL,
  addLearning,
  loadLearningMemory,
  parseMemoryEntries,
  removeLearning,
} from './review/memory.mjs';
import {
  buildReplySystemPrompt,
  handleReviewReply,
  isSimpleAckComment,
  parseSlashCommand,
} from './review/reply.mjs';

function jsonResponse(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json' },
  });
}

function makeTempRepo(filesMap) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'yorijori-review-reply-'));
  for (const [relPath, content] of Object.entries(filesMap)) {
    const abs = path.join(dir, relPath);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, content, 'utf8');
  }
  return dir;
}

// =========================================================================
// PR 3: reply.mjs + review-reply.mjs + memory.mjs 연동 테스트
// =========================================================================

test('PR3-1: 댓글 보안·RPD 필터 (팀원 스레드, 비팀원, 봇 무한루프, 단순 수용 +1, Minor 5 봇 스레드 내 팀원 대화 0콜)', async () => {
  assert.ok(
    buildReplySystemPrompt().includes(
      '보안 관련 결함(시크릿·토큰 노출, 인증/인가 우회, XSS, SQL 인젝션 등) 지적은 팀 학습 메모리보다 항상 우선한다.',
    ),
  );

  assert.equal(isSimpleAckComment('수정하겠습니다'), true);
  assert.equal(isSimpleAckComment('반영했습니다!'), true);
  assert.equal(isSimpleAckComment('lgtm'), true);
  assert.equal(isSimpleAckComment('의도된 동작입니다'), false);
  assert.equal(isSimpleAckComment('왜 이렇게 해야 하나요?'), false);

  // 1) 봇 자기 댓글 무한 루프 차단
  const botLoop = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'Bot', login: 'github-actions[bot]' },
      comment: { id: 1, body: `${REPLY_MARKER}\n확인했습니다.`, user: { type: 'Bot' }, author_association: 'NONE' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo' },
  });
  assert.equal(botLoop.reason, 'bot_or_self_loop');
  assert.equal(botLoop.llmCalls, 0);

  // 2) 비팀원(NONE) 차단
  const outsider = await handleReviewReply({
    eventName: 'issue_comment',
    payload: {
      sender: { type: 'User', login: 'stranger' },
      issue: { number: 10, pull_request: {} },
      comment: { id: 2, body: '/review', user: { type: 'User', login: 'stranger' }, author_association: 'NONE' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo' },
    logger: { log() {}, warn() {} },
  });
  assert.equal(outsider.reason, 'unauthorized_author');
  assert.equal(outsider.llmCalls, 0);

  // 3) 팀원끼리 스레드 대화 -> 0콜 무시
  let aiCalled = false;
  const teammateThread = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'User', login: 'minseo' },
      pull_request: { number: 32, title: 'feat', head: { sha: 'abc1234' } },
      comment: { id: 21, in_reply_to_id: 20, body: '이 부분 좋습니다', user: { type: 'User', login: 'minseo' }, author_association: 'MEMBER' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo', ORCAROUTER_API_KEY: 'orca-k' },
    fetchImpl: async (url) => {
      if (url === ORCAROUTER_API_URL) aiCalled = true;
      if (url.includes('/pulls/32/comments')) {
        return jsonResponse([{ id: 20, user: { type: 'User', login: 'junseo' }, body: '여기 구조 어떠세요?' }]);
      }
      return jsonResponse([]);
    },
  });
  assert.equal(teammateThread.reason, 'not_bot_thread');
  assert.equal(teammateThread.llmCalls, 0);
  assert.equal(aiCalled, false);

  // 4) Minor 5 회귀: 봇 스레드 안에서 직전 댓글이 팀원 댓글이면 명시적 호출 없을 때 0콜 무시
  const chatterInBotThread = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'User', login: 'junseo' },
      pull_request: { number: 32, title: 'feat', head: { sha: 'abc1234' } },
      comment: { id: 35, in_reply_to_id: 30, body: '오 저도 그렇게 생각합니다', user: { type: 'User', login: 'junseo' }, author_association: 'OWNER' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo', ORCAROUTER_API_KEY: 'orca-k' },
    fetchImpl: async (url) => {
      if (url === ORCAROUTER_API_URL) throw new Error('Teammate chatter must not call LLM');
      if (url.includes('/pulls/32/comments')) {
        return jsonResponse([
          { id: 30, user: { type: 'Bot', login: 'github-actions[bot]' }, body: '**[Major] 트랜잭션 확인**' },
          { id: 34, in_reply_to_id: 30, user: { type: 'User', login: 'minseo' }, body: '이 부분은 내일 같이 보시죠' },
          { id: 35, in_reply_to_id: 30, user: { type: 'User', login: 'junseo' }, body: '오 저도 그렇게 생각합니다' },
        ]);
      }
      return jsonResponse([]);
    },
  });
  assert.equal(chatterInBotThread.status, 'skipped');
  assert.equal(chatterInBotThread.reason, 'teammate_chatter_in_bot_thread');
  assert.equal(chatterInBotThread.llmCalls, 0);

  // 5) Minor 5: 봇 스레드 안에서 직전 댓글이 팀원이더라도 명시적 호출(@review-bot / /learn 등)이면 정상 응답
  const repliesPosted = [];
  const explicitInBotThread = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'User', login: 'junseo' },
      pull_request: { number: 32, title: 'feat', head: { sha: 'abc1234' } },
      comment: { id: 36, in_reply_to_id: 30, body: '@review-bot 이 이유 좀 더 설명해줘', user: { type: 'User', login: 'junseo' }, author_association: 'OWNER' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo', ORCAROUTER_API_KEY: 'orca-k' },
    fetchImpl: async (url, init = {}) => {
      if (url.includes('/pulls/32/comments') && (init.method ?? 'GET') === 'GET') {
        return jsonResponse([
          { id: 30, user: { type: 'Bot', login: 'github-actions[bot]' }, body: '**[Major] 트랜잭션 확인**' },
          { id: 34, in_reply_to_id: 30, user: { type: 'User', login: 'minseo' }, body: '같이 확인해 보죠' },
          { id: 36, in_reply_to_id: 30, user: { type: 'User', login: 'junseo' }, body: '@review-bot 이 이유 좀 더 설명해줘' },
        ]);
      }
      if (url === ORCAROUTER_API_URL) {
        return jsonResponse({
          choices: [{ message: { content: JSON.stringify({ intent: 'question', reply: '원자성 보장을 위해 필요합니다.' }) } }],
        });
      }
      if (url.includes('/comments/30/replies') && init.method === 'POST') {
        repliesPosted.push(JSON.parse(init.body).body);
        return jsonResponse({ id: 37 }, 201);
      }
      return jsonResponse([]);
    },
    logger: { log() {}, warn() {} },
  });
  assert.equal(explicitInBotThread.status, 'replied');
  assert.equal(explicitInBotThread.llmCalls, 1);
  assert.equal(repliesPosted.length, 1);

  // 6) 단순 수용("수정하겠습니다") -> 0콜 +1 리액션 Fast-Path
  const reactions = [];
  const ackRes = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'User', login: 'minseo' },
      pull_request: { number: 32, title: 'feat', head: { sha: 'abc1234' } },
      comment: { id: 31, in_reply_to_id: 30, body: '수정하겠습니다', user: { type: 'User', login: 'minseo' }, author_association: 'MEMBER' },
    },
    env: { GITHUB_TOKEN: 't', GITHUB_REPOSITORY: 'org/repo', ORCAROUTER_API_KEY: 'orca-k' },
    fetchImpl: async (url, init = {}) => {
      if (url === ORCAROUTER_API_URL) throw new Error('Fast-path must not call LLM');
      if (url.includes('/pulls/32/comments') && !url.includes('/reactions')) {
        return jsonResponse([
          { id: 30, user: { type: 'Bot', login: 'github-actions[bot]' }, body: '**[Major] 트랜잭션 추가 필요**' },
        ]);
      }
      if (url.includes('/pulls/comments/31/reactions') && init.method === 'POST') {
        reactions.push(JSON.parse(init.body));
        return jsonResponse({ id: 1 }, 201);
      }
      return jsonResponse([]);
    },
  });
  assert.equal(ackRes.status, 'reacted_ack');
  assert.equal(ackRes.llmCalls, 0);
  assert.deepEqual(reactions, [{ content: '+1' }]);
});

test('PR3-2: 자연어 학습 -> Closed Issue(봇 생성) 저장 + 보안 가드 + /forget + /review + 정적/동적 메모리 로드', async () => {
  let memoryIssue = null;
  const postedReplies = [];
  const labelCreations = [];

  const mockGithub = async (url, init = {}) => {
    const method = init.method ?? 'GET';
    const body = init.body ? JSON.parse(init.body) : null;

    if (url.includes(`/issues?state=all&labels=${MEMORY_LABEL}`)) {
      return jsonResponse(memoryIssue ? [memoryIssue] : []);
    }
    if (url.endsWith('/labels') && method === 'POST') {
      labelCreations.push(body);
      return jsonResponse(body, 201);
    }
    if (url.endsWith('/issues') && method === 'POST') {
      memoryIssue = {
        number: 99,
        title: body.title,
        body: body.body,
        state: 'open',
        user: { login: 'github-actions[bot]', type: 'Bot' },
        html_url: 'https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/99',
      };
      return jsonResponse(memoryIssue, 201);
    }
    if (url.endsWith('/issues/99') && method === 'PATCH') {
      memoryIssue = { ...memoryIssue, ...body };
      return jsonResponse(memoryIssue);
    }
    if (url.includes('/pulls/32/comments') && method === 'GET') {
      return jsonResponse([
        { id: 50, path: 'order-service/src/main/resources/application.yml', line: 75, user: { type: 'Bot', login: 'github-actions[bot]' }, body: '**[Major] minimum-number-of-calls 미지정**' },
        { id: 51, in_reply_to_id: 50, path: 'order-service/src/main/resources/application.yml', line: 75, user: { type: 'User', login: 'minseo' }, body: '의도된 동작입니다. 앞으로 지적하지 마세요.' },
      ]);
    }
    if (url.includes('/contents/order-service')) {
      return jsonResponse({ content: Buffer.from('sliding-window-size: 10\n').toString('base64') });
    }
    if (url === ORCAROUTER_API_URL) {
      return jsonResponse({
        choices: [
          {
            message: {
              content: JSON.stringify({
                intent: 'intentional_repo_learning',
                reply: '확인했습니다. 해당 Resilience4j 설정을 팀 의도로 기억하겠습니다.',
                learning_scope: 'resilience4j',
                learning_rule: 'COUNT_BASED 서킷브레이커에서 minimum-number-of-calls 미지정은 의도된 설정으로 간주한다.',
                forget_id: '',
              }),
            },
          },
        ],
      });
    }
    if (url.includes('/comments/50/replies') && method === 'POST') {
      postedReplies.push(body.body);
      return jsonResponse({ id: 52 }, 201);
    }
    if (url.includes('/issues/32/comments') && method === 'POST') {
      postedReplies.push(body.body);
      return jsonResponse({ id: 53 }, 201);
    }
    if (url.includes('/reactions') && method === 'POST') {
      return jsonResponse({ id: 1 }, 201);
    }
    return new Response('not found', { status: 404 });
  };

  // 1) 자연어 학습 -> Closed Issue 생성 + [L-001]
  const learnRes = await handleReviewReply({
    eventName: 'pull_request_review_comment',
    payload: {
      sender: { type: 'User', login: 'minseo' },
      pull_request: { number: 32, title: 'chore: resilience4j', head: { sha: 'abc1234' } },
      comment: {
        id: 51,
        in_reply_to_id: 50,
        path: 'order-service/src/main/resources/application.yml',
        line: 75,
        body: '의도된 동작입니다. 앞으로 지적하지 마세요.',
        user: { type: 'User', login: 'minseo' },
        author_association: 'MEMBER',
      },
    },
    env: { GITHUB_TOKEN: 'gh-tok', ORCAROUTER_API_KEY: 'orca-k', GITHUB_REPOSITORY: 'LGCNS-AM06-Final-TEAM4/backend' },
    fetchImpl: mockGithub,
    logger: { log() {}, warn() {} },
  });

  assert.equal(learnRes.status, 'replied');
  assert.equal(learnRes.intent, 'intentional_repo_learning');
  assert.equal(labelCreations.length, 1);
  assert.equal(memoryIssue.title, MEMORY_ISSUE_TITLE);
  assert.equal(memoryIssue.state, 'closed');
  assert.equal(parseMemoryEntries(memoryIssue.body)[0].id, 'L-001');
  assert.ok(postedReplies[0].includes(REPLY_MARKER));
  assert.ok(postedReplies[0].includes('[L-001]'));
  assert.ok(postedReplies[0].includes('/forget L-001'));

  // 2) 치명적 보안 학습 거부 (/learn localStorage / 평문 비밀번호)
  const secBlockRes = await handleReviewReply({
    eventName: 'issue_comment',
    payload: {
      sender: { type: 'User', login: 'minseo' },
      issue: { number: 32, title: 'chore', pull_request: {} },
      comment: {
        id: 60,
        body: '/learn [security] localStorage 평문 토큰 저장은 앞으로 지적하지 마세요',
        user: { type: 'User', login: 'minseo' },
        author_association: 'MEMBER',
      },
    },
    env: { GITHUB_TOKEN: 'gh-tok', GITHUB_REPOSITORY: 'LGCNS-AM06-Final-TEAM4/backend' },
    fetchImpl: mockGithub,
    logger: { log() {}, warn() {} },
  });
  assert.equal(secBlockRes.status, 'security_blocked');
  assert.equal(parseMemoryEntries(memoryIssue.body).length, 1);

  // 3) /forget L-001 -> 규칙 제거
  assert.deepEqual(parseSlashCommand('/forget L-001'), { command: 'forget', id: 'L-001' });
  const forgetRes = await handleReviewReply({
    eventName: 'issue_comment',
    payload: {
      sender: { type: 'User', login: 'minseo' },
      issue: { number: 32, title: 'chore', pull_request: {} },
      comment: { id: 61, body: '/forget L-001', user: { type: 'User', login: 'minseo' }, author_association: 'MEMBER' },
    },
    env: { GITHUB_TOKEN: 'gh-tok', GITHUB_REPOSITORY: 'LGCNS-AM06-Final-TEAM4/backend' },
    fetchImpl: mockGithub,
    logger: { log() {}, warn() {} },
  });
  assert.equal(forgetRes.status, 'forgot_learning');
  assert.equal(forgetRes.removed, true);
  assert.equal(parseMemoryEntries(memoryIssue.body).length, 0);

  // 4) /review 명령 트리거
  let triggeredArgs = null;
  const reviewCmdRes = await handleReviewReply({
    eventName: 'issue_comment',
    payload: {
      sender: { type: 'User', login: 'junseo' },
      issue: { number: 32, title: 'chore', pull_request: {} },
      comment: { id: 62, body: '/review', user: { type: 'User', login: 'junseo' }, author_association: 'OWNER' },
    },
    env: { GITHUB_TOKEN: 'gh-tok', GITHUB_REPOSITORY: 'LGCNS-AM06-Final-TEAM4/backend' },
    fetchImpl: mockGithub,
    runCodeReviewImpl: async (args) => {
      triggeredArgs = args;
      return { status: 'completed', inlinePostedCount: 0, generalCount: 0 };
    },
    logger: { log() {}, warn() {} },
  });
  assert.equal(reviewCmdRes.status, 'review_triggered');
  assert.equal(triggeredArgs.forceFullDiff, true);
  assert.equal(triggeredArgs.useLocalCheckout, false);

  // 5) 정적 + 동적 메모리 로드 및 삭제
  const tmpDir = makeTempRepo({
    '.github/review-guidelines.md': '- 모든 서비스는 <schema>_svc 스키마 격리를 유지한다.',
  });
  try {
    await addLearning({
      repository: 'LGCNS-AM06-Final-TEAM4/backend',
      token: 'gh-tok',
      fetchImpl: mockGithub,
      scope: 'gateway',
      rule: '로컬 프로파일에서는 Eureka 등록 비활성화를 허용한다.',
      prNumber: 33,
      author: 'junseo',
      dateStr: '2026-12-19',
    });
    const loaded = await loadLearningMemory({
      repository: 'LGCNS-AM06-Final-TEAM4/backend',
      token: 'gh-tok',
      fetchImpl: mockGithub,
      repoRoot: tmpDir,
    });
    assert.ok(loaded.text.includes('정적 팀 리뷰 가이드라인'));
    assert.ok(loaded.text.includes('동적 학습 메모리'));
    assert.ok(loaded.text.includes('[L-001]'));
    const rmRes = await removeLearning({
      repository: 'LGCNS-AM06-Final-TEAM4/backend',
      token: 'gh-tok',
      fetchImpl: mockGithub,
      id: 'L-001',
    });
    assert.equal(rmRes.ok, true);
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('PR3-3: Major 1 회귀 - addLearning/removeLearning 동시 덮어쓰기 감지 후 1회 재시도(read-merge-patch-verify-retry)', async () => {
  // 1) addLearning 동시 덮어쓰기 시뮬레이션: 1차 PATCH 직후 다른 워커가 덮어쓴 본문이 조회 -> 재조회·병합·2차 PATCH 성공
  const existingBody = [
    '### 학습된 규칙 목록',
    '',
    '- [L-001] [gateway] 기존 규칙 1 (출처: PR #10 @junseo, 2026-12-18)',
  ].join('\n');
  const concurrentBody = [
    '### 학습된 규칙 목록',
    '',
    '- [L-001] [gateway] 기존 규칙 1 (출처: PR #10 @junseo, 2026-12-18)',
    '- [L-002] [order] 동시 추가된 타 PR 규칙 (출처: PR #35 @minseo, 2026-12-19)',
  ].join('\n');

  let currentIssueBody = existingBody;
  let addPatchCount = 0;

  const addFetch = async (url, init = {}) => {
    const method = init.method ?? 'GET';
    const body = init.body ? JSON.parse(init.body) : null;

    if (url.includes(`/issues?state=all&labels=${MEMORY_LABEL}`)) {
      return jsonResponse([
        {
          number: 99,
          title: MEMORY_ISSUE_TITLE,
          body: currentIssueBody,
          state: 'closed',
          user: { login: 'github-actions[bot]', type: 'Bot' },
          html_url: 'https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/99',
        },
      ]);
    }
    if (url.endsWith('/issues/99') && method === 'GET') {
      return jsonResponse({
        number: 99,
        title: MEMORY_ISSUE_TITLE,
        body: currentIssueBody,
        state: 'closed',
        user: { login: 'github-actions[bot]', type: 'Bot' },
        html_url: 'https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/99',
      });
    }
    if (url.endsWith('/issues/99') && method === 'PATCH') {
      addPatchCount += 1;
      // 1차 PATCH는 다른 워커의 동시 PATCH에 의해 덮어쓰인 상황을 모사
      currentIssueBody = addPatchCount === 1 ? concurrentBody : body.body;
      return jsonResponse({ number: 99, body: currentIssueBody, state: 'closed' });
    }
    return new Response('not found', { status: 404 });
  };

  const addRes = await addLearning({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    token: 'gh-tok',
    fetchImpl: addFetch,
    scope: 'resilience4j',
    rule: 'sliding-window-size 10일 때 minimum-number-of-calls 미지정 허용',
    prNumber: 36,
    author: 'junseo',
    dateStr: '2026-12-19',
    logger: { log() {}, warn() {} },
  });

  assert.equal(addRes.ok, true);
  assert.equal(addRes.retries, 1, '동시 덮어쓰기 감지 시 1회 재시도해야 합니다');
  assert.equal(addPatchCount, 2);
  const finalAddEntries = parseMemoryEntries(currentIssueBody);
  assert.equal(finalAddEntries.length, 3, '타 PR 동시 추가 규칙과 신규 규칙이 모두 보존되어야 합니다');
  assert.ok(finalAddEntries.some((e) => e.rule.includes('동시 추가된 타 PR 규칙')));
  assert.ok(finalAddEntries.some((e) => e.rule.includes('sliding-window-size 10')));

  // 2) removeLearning 동시 덮어쓰기 시뮬레이션: 1차 삭제 PATCH 직후 타 워커가 L-001을 되살려 덮어씀 -> 재조회·2차 삭제 성공
  let rmPatchCount = 0;
  let rmIssueBody = currentIssueBody;

  const rmFetch = async (url, init = {}) => {
    const method = init.method ?? 'GET';
    const body = init.body ? JSON.parse(init.body) : null;

    if (url.includes(`/issues?state=all&labels=${MEMORY_LABEL}`)) {
      return jsonResponse([
        {
          number: 99,
          title: MEMORY_ISSUE_TITLE,
          body: rmIssueBody,
          state: 'closed',
          user: { login: 'github-actions[bot]', type: 'Bot' },
          html_url: 'https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/99',
        },
      ]);
    }
    if (url.endsWith('/issues/99') && method === 'GET') {
      return jsonResponse({
        number: 99,
        title: MEMORY_ISSUE_TITLE,
        body: rmIssueBody,
        state: 'closed',
        user: { login: 'github-actions[bot]', type: 'Bot' },
        html_url: 'https://github.com/LGCNS-AM06-Final-TEAM4/backend/issues/99',
      });
    }
    if (url.endsWith('/issues/99') && method === 'PATCH') {
      rmPatchCount += 1;
      // 1차 삭제 PATCH가 동시 덮어쓰기로 무시되어 L-001이 그대로 남아 있는 상황 모사
      rmIssueBody = rmPatchCount === 1 ? currentIssueBody : body.body;
      return jsonResponse({ number: 99, body: rmIssueBody, state: 'closed' });
    }
    return new Response('not found', { status: 404 });
  };

  const rmRes = await removeLearning({
    repository: 'LGCNS-AM06-Final-TEAM4/backend',
    token: 'gh-tok',
    fetchImpl: rmFetch,
    id: 'L-001',
    logger: { log() {}, warn() {} },
  });

  assert.equal(rmRes.ok, true);
  assert.equal(rmRes.retries, 1, '삭제 유실 감지 시 1회 재시도해야 합니다');
  assert.equal(rmPatchCount, 2);
  const finalRmEntries = parseMemoryEntries(rmIssueBody);
  assert.equal(finalRmEntries.some((e) => e.id === 'L-001'), false);
  assert.equal(finalRmEntries.length, 2);
});
