// 프론트엔드와 백엔드 저장소가 같은 내용으로 두는 시험 도구다. GitHub, 모델, Discord를 흉내 낸다.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

import * as bot from './code-review.mjs';

const LLM_URL = bot.ORCAROUTER_API_URL ?? bot.ORCAROUTER_URL;
export const BOT_USER = { type: 'Bot', login: 'github-actions[bot]' };
export const HOOK = 'https://discord.com/api/webhooks/111222333/hook-secret-token';
export const KEY = 'sk-test-secret-value';

export const json = (body, status = 200) => new Response(JSON.stringify(body), { status });
export const patchOf = (lines) =>
  [`@@ -0,0 +1,${lines} @@`]
    .concat(Array.from({ length: lines }, (_, i) => `+  value${i} = "${'a'.repeat(45)}";`))
    .join('\n');
export const changed = (filename, lines = 200) => ({
  filename,
  status: 'modified',
  changes: lines,
  patch: patchOf(lines),
});
export const answer = (data, extra = {}) =>
  json({ choices: [{ message: { content: JSON.stringify(data) }, ...extra }] });
export const cleanReview = (summary = '변경을 정리했습니다.') => ({
  summary,
  score: 9,
  risk: '낮음',
  verdict: '머지 가능',
  highlights: [],
  walkthrough: [],
  findings: [],
});
export const finding = (filePath, title, line = 1) => ({
  path: filePath,
  line,
  severity: 'Major',
  confidence: 0.95,
  verification_basis: 'code_only',
  evidence: 'x',
  title,
  body: '설명',
});
export const timeoutError = () =>
  new DOMException('The operation was aborted due to timeout', 'TimeoutError');

/** 봇을 한 번 돌리고 바깥으로 나간 요청을 모두 돌려준다. llm(요청, 순서)이 모델 응답을 정한다. */
export async function run({
  files,
  llm,
  head = 'aaaa111',
  issueComments = [],
  reviewComments = [],
  compareFiles = null,
  env = {},
  onGet,
  options = {},
}) {
  const log = { llm: [], summaries: [], reviews: [], discord: [], text: [] };
  const write = (...args) => log.text.push(args.join(' '));
  const stepSummary = path.join(fs.mkdtempSync(path.join(os.tmpdir(), 'review-v4-')), 'summary.md');
  const pr = { title: '제목', body: '본문', head: { sha: head }, user: { login: 'dev' } };
  const state = { pr, issueComments, reviewComments };

  log.result = await bot.runCodeReview({
    env: {
      GITHUB_TOKEN: 'gh-secret-token',
      ORCAROUTER_API_KEY: KEY,
      GITHUB_REPOSITORY: 'team/repo',
      PR_NUMBER: '7',
      GITHUB_STEP_SUMMARY: stepSummary,
      DISCORD_WEBHOOK_CI_ALERT: HOOK,
      ...env,
    },
    repoRoot: path.dirname(stepSummary),
    logger: { log: write, warn: write },
    sleepImpl: async () => {},
    fetchImpl: async (url, init = {}) => {
      const method = init.method ?? 'GET';
      const body = init.body ? JSON.parse(init.body) : null;
      if (url === LLM_URL) {
        const [system, user] = body.messages.map((message) => message.content);
        log.llm.push({ system, user });
        const isVerify = system.includes('verdicts');
        return llm({ system, user, init, isVerify, model: body.model }, log.llm.length);
      }
      if (url.startsWith('https://discord.com/')) {
        log.discord.push(init.body);
        return new Response(null, { status: 204 });
      }
      if (method === 'GET') onGet?.(url, state, log);
      if (method !== 'GET' && url.endsWith('/reviews')) log.reviews.push(body);
      else if (method !== 'GET' && url.includes('/issues/')) {
        log.summaries.push({ method, url, body: body.body });
      }
      if (method !== 'GET') return json({ id: 1 });
      if (/\/pulls\/7$/.test(url)) return json(state.pr);
      if (url.includes('/pulls/7/files')) return json(files);
      if (url.includes('/compare/') && compareFiles) {
        return json({ status: 'ahead', commits: [], files: compareFiles });
      }
      if (url.includes('/issues/7/comments')) return json(state.issueComments);
      if (url.includes('/pulls/7/comments')) return json(state.reviewComments);
      return json([]);
    },
    ...options,
  });
  log.stepSummary = fs.existsSync(stepSummary) ? fs.readFileSync(stepSummary, 'utf8') : '';
  return log;
}
