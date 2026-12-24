// 프론트엔드와 백엔드 저장소가 같은 내용으로 두는 시험이다.
import assert from 'node:assert/strict';
import test from 'node:test';

import {
  MAX_LLM_CALLS,
  balanceFiles,
  collectSecrets,
  createCallBudget,
  describeScope,
  findFilesWithoutDiff,
  formatCoverageNotices,
  formatUnseenMarker,
  readUnseenMarker,
  rebalanceChunks,
  reviewInChunks,
} from './review/core.mjs';

const file = (filename, size = 10, text = '') => ({ filename, patch: text + 'x'.repeat(size) });
const names = (files) => files.map((f) => f.filename);

/** 정해 둔 결과를 차례로 돌려주는 가짜 묶음 호출. 실제처럼 호출할 때마다 상한에서 하나를 쓴다. */
function fakeCalls(outcomes) {
  const budget = createCallBudget();
  const calls = [];
  const callChunk = async (files, options) => {
    calls.push({ files: names(files), ...options });
    if (!budget.take()) return { failure: 'other', omittedPaths: [] };
    const outcome = outcomes.shift() ?? 'ok';
    return outcome === 'ok'
      ? { review: { files: names(files) }, omittedPaths: [] }
      : { failure: outcome, omittedPaths: [] };
  };
  return { budget, calls, callChunk, requestTimeoutMs: 100 };
}

test('묶음이 여러 개면 나란히 시작하고, 실패한 묶음은 다시 부르지 않고 파일 이름을 남긴다', async () => {
  const fake = fakeCalls(['ok', 'timeout', 'ok']);
  const chunks = [[file('a.ts')], [file('b.ts'), file('c.ts')], [file('d.ts')]];
  const result = await reviewInChunks({ chunks, ...fake });
  assert.equal(fake.budget.used, 3);
  assert.equal(result.reviews.length, 2);
  assert.deepEqual(result.failedPaths, ['b.ts', 'c.ts']);
  assert.ok(fake.calls.every((call) => call.timeoutMs === 100 && call.allowCompact));
});

test('묶음이 하나면 시간을 더 주고, 성공하면 한 번만 부른다', async () => {
  const fake = fakeCalls(['ok']);
  await reviewInChunks({ chunks: [[file('a.ts'), file('b.ts')]], ...fake });
  assert.equal(fake.budget.used, 1);
  assert.equal(fake.calls[0].timeoutMs, 160);
});

for (const failure of ['timeout', 'length']) {
  test(`묶음 하나가 ${failure}로 실패하면 2묶음으로 나눠 다시 하고 2차 검증 한 번을 남긴다`, async () => {
    const fake = fakeCalls([failure, 'ok', 'ok']);
    const files = ['a.ts', 'b.ts', 'c.ts', 'd.ts'].map((name) => file(name, 20_000));
    const result = await reviewInChunks({ chunks: [files], ...fake });
    assert.equal(fake.budget.used, 3);
    assert.equal(fake.budget.max, MAX_LLM_CALLS);
    assert.deepEqual(result.reviews.flatMap((r) => r.files).sort(), names(files));
    assert.deepEqual(result.failedPaths, []);
    assert.equal(fake.budget.take(), true);
    assert.equal(fake.budget.take(), false, '다섯 번째 호출은 막아야 한다');
  });
}

test('429 같은 다른 실패와 파일 하나짜리 PR은 나눠서 다시 부르지 않는다', async () => {
  const rateLimited = fakeCalls(['other']);
  await reviewInChunks({ chunks: [[file('a.ts'), file('b.ts')]], ...rateLimited });
  assert.equal(rateLimited.budget.used, 1);

  const oneFile = fakeCalls(['timeout']);
  const result = await reviewInChunks({ chunks: [[file('a.ts')]], ...oneFile });
  assert.equal(oneFile.budget.used, 1);
  assert.deepEqual(result.failedPaths, ['a.ts']);
});

test('이미 호출을 둘 썼으면 길이 초과는 줄인 요청 한 번으로만 다시 한다', async () => {
  const fake = fakeCalls(['length', 'ok']);
  fake.budget.take();
  await reviewInChunks({ chunks: [[file('a.ts'), file('b.ts')]], ...fake });
  assert.equal(fake.budget.used, 3);
  assert.equal(fake.calls[1].useCompact, true);
});

test('나눠서 다시 한 것 중 일부가 실패하면 그 파일만 못 본 것으로 남긴다', async () => {
  const fake = fakeCalls(['timeout', 'ok', 'timeout']);
  const files = [file('a/one.ts', 30_000), file('b/two.ts', 30_000)];
  const result = await reviewInChunks({ chunks: [files], ...fake });
  assert.equal(result.reviews.length, 1);
  assert.equal(result.failedPaths.length, 1);
});

test('큰 묶음은 같은 개수로 고르게 나누고 파일을 빠뜨리지 않는다', () => {
  const chunks = [[file('README.md', 900)], [file('build.gradle', 900)], []];
  for (let i = 0; i < 24; i += 1) chunks[2].push(file(`event/File${i}.java`, 4_500));
  const balanced = rebalanceChunks(chunks);
  assert.equal(balanced.length, 3);
  assert.deepEqual(names(balanced.flat()).sort(), names(chunks.flat()).sort());
  const sizes = balanced.map((files) => files.reduce((sum, f) => sum + f.patch.length, 0));
  assert.ok(Math.max(...sizes) < 50_000, `한쪽으로 몰리면 안 된다: ${sizes}`);

  const small = [[file('a/x.ts')], [file('b/y.ts')]];
  assert.equal(rebalanceChunks(small), small, '작으면 모듈 묶음을 그대로 둔다');
});

test('같은 폴더의 작은 파일도 정해진 수로 나뉜다', () => {
  const files = [file('app/One.java'), file('app/Two.java'), file('app/Three.java')];
  assert.equal(balanceFiles(files, 2).length, 2);
  const withBig = balanceFiles([file('app/Big.java', 90_000), ...files], 2);
  assert.deepEqual(withBig.map(names)[0], ['app/Big.java'], '큰 파일은 따로 둔다');
});

test('서로 이름을 부르는 파일은 같은 묶음에 둔다', () => {
  const bins = balanceFiles(
    [
      file('x/OrderService.java', 20_000),
      file('y/CartService.java', 19_000),
      file('z/CartServiceTest.java', 5_000, 'new CartService()'),
      file('w/OrderServiceTest.java', 4_000, 'new OrderService()'),
    ],
    2,
  );
  const together = (a, b) => bins.some((bin) => names(bin).includes(a) && names(bin).includes(b));
  assert.ok(together('x/OrderService.java', 'w/OrderServiceTest.java'));
  assert.ok(together('y/CartService.java', 'z/CartServiceTest.java'));
});

test('웹훅은 쿼리를 뗀 주소와 토큰까지, 키는 켜지 않은 것까지 가릴 목록에 넣는다', () => {
  const secrets = collectSecrets({
    DISCORD_WEBHOOK_X: 'https://discord.com/api/webhooks/1/token-abcdef?wait=true',
    OPENROUTER_API_KEY: 'open-key',
    HOME: '/home/dev',
  });
  assert.ok(secrets.includes('token-abcdef') && secrets.includes('open-key'));
  assert.ok(secrets.includes('https://discord.com/api/webhooks/1/token-abcdef'));
  assert.ok(!secrets.includes('/home/dev'));
});

test('못 본 파일을 이름으로 알리고, 내용 변경이 없는 이름 변경은 못 본 파일로 치지 않는다', () => {
  const [failed, omitted] = formatCoverageNotices({
    failedPaths: Array.from({ length: 10 }, (_, i) => `f${i}.ts`),
    omittedPaths: ['big.ts', 'big.ts'],
  });
  assert.match(failed, /파일 10개: `f0\.ts`.* 외 2개/);
  assert.match(omitted, /파일 1개: `big\.ts`/);
  assert.match(formatCoverageNotices({ failedPaths: ['a\n@org/team\nb'] })[0], /`a @org\/team b`/);
  const body = (end) => `요약 <!-- yorijori-unseen decoy.ts -->\n끝${end}`;
  const marker = formatUnseenMarker(['a b.ts', 'c-->.ts']);
  assert.deepEqual(readUnseenMarker(body(`\n${marker}`)), ['a b.ts', 'c-->.ts']);
  assert.deepEqual(readUnseenMarker(body('')), [], '댓글 끝이 아니면 읽지 않는다');
  assert.deepEqual(readUnseenMarker(body('\n<!-- yorijori-unseen %ZZ ok.ts -->')), ['ok.ts']);
  assert.deepEqual(readUnseenMarker('다른 글'), []);
  const files = [
    { filename: 'renamed.ts', status: 'renamed', changes: 0 },
    { filename: 'huge.ts', status: 'modified', changes: 9_000 },
    { filename: 'package-lock.json', changes: 9_000 },
  ];
  assert.deepEqual(
    findFilesWithoutDiff(files, (name) => name === 'package-lock.json'),
    ['huge.ts'],
  );
});

test('나눠 검토할 때만 범위를 알리고, 번호나 나눔 표현은 쓰지 않는다', () => {
  assert.equal(describeScope(3, 1), '');
  assert.doesNotMatch(describeScope(3, 2), /\d\/\d|청크/);
});
