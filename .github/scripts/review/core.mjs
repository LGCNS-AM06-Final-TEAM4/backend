// 프론트엔드와 백엔드 저장소가 같은 내용으로 두는 파일이다. 한쪽을 고치면 다른 쪽도 그대로 맞춘다.
import fs from 'node:fs';

export const CHUNK_TARGET_CHARS = 28_000;
export const MAX_LLM_CALLS = 4;
export const POST_RESERVE_MS = 60_000;
// 나란히 돌 것이 없는 PR은 한 요청에 시간을 더 준다(150초 요청이면 240초).
export const SINGLE_CHUNK_TIMEOUT_FACTOR = 1.6;

const MAX_LISTED_PATHS = 8;

/**
 * PR 하나의 LLM 호출 규칙을 한곳에서 지킨다.
 * - 요청 하나는 429로 한 번, 길이 초과로 한 번까지만 다시 보낸다(v3와 같다).
 * - 길이 초과로 줄여 보내는 횟수는 v3 묶음에서 줄일 수 있던 만큼(compactRetries)을 넘지 않는다.
 * - 묶음 하나를 나눠 다시 할 때만 상한을 걸어, 2차 검증까지 MAX_LLM_CALLS를 넘지 않게 한다.
 */
export function createCallBudget({ compactRetries = Number.POSITIVE_INFINITY } = {}) {
  return {
    used: 0,
    compactRetries,
    max: Number.POSITIVE_INFINITY,
    take() {
      if (this.used >= this.max) return false;
      this.used += 1;
      return true;
    },
    trackRetries() {
      const retried = new Set();
      return (kind) => {
        if (retried.has(kind) || this.used >= this.max) return false;
        if (kind === 'compact') {
          if (this.compactRetries <= 0) return false;
          this.compactRetries -= 1;
        }
        retried.add(kind);
        return true;
      };
    },
    /** 2차 검증 한 번을 남기고 나눠 쓸 수 있는 호출 수 */
    splitCalls() {
      return Math.max(0, MAX_LLM_CALLS - 1 - this.used);
    },
    limitTo(calls) {
      this.max = this.used + calls;
    },
  };
}

export function reserveDeadline(deadline, reserveMs = POST_RESERVE_MS) {
  const remainingMs = () => Math.max(0, deadline.remainingMs() - reserveMs);
  return {
    remainingMs,
    isExpired: () => remainingMs() <= 0,
    capTimeout: (requestedMs) => Math.min(requestedMs, remainingMs()),
  };
}

const patchSize = (file) => (file.patch?.length ?? 0) + file.filename.length + 60;
const directoryOf = (filename) => filename.split('/').slice(0, -1).join('/');
const stemOf = (filename) => filename.split('/').pop().split('.')[0];

function linkScore(a, b) {
  const refers = (from, to) =>
    stemOf(to.filename).length >= 4 && (from.patch ?? '').includes(stemOf(to.filename));
  const links = Number(refers(a, b)) + Number(refers(b, a));
  return links * 2 + Number(directoryOf(a.filename) === directoryOf(b.filename));
}

/** 파일을 정해진 묶음 수로 고르게 나누되, 서로 이름을 부르거나 같은 폴더인 파일은 모아 둔다. */
export function balanceFiles(files, count) {
  const total = files.reduce((sum, file) => sum + patchSize(file), 0);
  const limit = (total / count) * 1.15;
  const bins = Array.from({ length: count }, () => ({ files: [], size: 0 }));

  for (const file of [...files].sort((a, b) => patchSize(b) - patchSize(a))) {
    const size = patchSize(file);
    const lightest = bins.reduce((min, bin) => (bin.size < min.size ? bin : min));
    let target = lightest;
    let best = 0;
    for (const bin of bins) {
      if (bin.size + size > limit) continue;
      const score = bin.files.reduce((sum, other) => sum + linkScore(file, other), 0);
      if (score > best) {
        best = score;
        target = bin;
      }
    }
    target.files.push(file);
    target.size += size;
  }
  return bins.map((bin) => bin.files).filter((list) => list.length > 0);
}

/** 묶음 수는 그대로 두고, 한 묶음이 너무 클 때만 크기를 고르게 맞춘다. */
export function rebalanceChunks(chunks) {
  const largest = Math.max(
    0,
    ...chunks.map((files) => files.reduce((s, f) => s + patchSize(f), 0)),
  );
  if (chunks.length < 2 || largest <= CHUNK_TARGET_CHARS) return chunks;
  return balanceFiles(chunks.flat(), chunks.length);
}

/**
 * 묶음을 나란히 검토한다. 묶음이 하나뿐인 PR이 시간이나 길이 초과로 실패했을 때만
 * 2차 검증 한 번을 남긴 나머지 호출로 파일을 나눠 다시 검토한다.
 * callChunk는 { review, failure: 'timeout' | 'length' | 'other', omittedPaths }를 돌려준다.
 */
export async function reviewInChunks({ chunks, callChunk, budget, requestTimeoutMs }) {
  const run = (groups, options) =>
    Promise.all(groups.map((files) => callChunk(files, { total: groups.length, ...options })));

  let groups = chunks;
  const single = groups.length === 1;
  const canSplit = single && groups[0].length > 1;
  let results = await run(groups, {
    timeoutMs: single ? requestTimeoutMs * SINGLE_CHUNK_TIMEOUT_FACTOR : requestTimeoutMs,
    allowCompact: !canSplit,
  });

  const { review, failure } = results[0] ?? {};
  if (canSplit && !review && (failure === 'timeout' || failure === 'length')) {
    const calls = Math.min(groups[0].length, budget.splitCalls());
    if (calls > 0 && (calls > 1 || failure === 'length')) {
      groups = balanceFiles(groups[0], calls);
      budget.limitTo(groups.length);
      results = await run(groups, { timeoutMs: requestTimeoutMs, useCompact: calls === 1 });
    }
    budget.limitTo(Math.max(0, MAX_LLM_CALLS - budget.used));
  }

  return {
    reviews: results.map((result) => result.review).filter(Boolean),
    failedPaths: groups.flatMap((files, i) =>
      results[i].review ? [] : files.map((file) => file.filename),
    ),
    omittedPaths: results.flatMap((result) => (result.review ? result.omittedPaths : [])),
  };
}

function formatPathList(paths) {
  const unique = [...new Set(paths)];
  const listed = unique
    .slice(0, MAX_LISTED_PATHS)
    .map((path) => `\`${path.replace(/[`\r\n]+/g, ' ')}\``);
  const rest = unique.length - listed.length;
  return `${unique.length}개: ${listed.join(', ')}${rest > 0 ? ` 외 ${rest}개` : ''}`;
}

export function formatCoverageNotices({ failedPaths = [], omittedPaths = [] } = {}) {
  const notices = [];
  if (failedPaths.length > 0) {
    notices.push(
      `> 모델 오류나 시간 초과로 검토하지 못한 파일 ${formatPathList(failedPaths)}. 다음 커밋 때 다시 검토하고, 바로 보려면 \`/review\` 댓글을 남겨 주세요.`,
    );
  }
  if (omittedPaths.length > 0) {
    notices.push(
      `> 변경이 너무 길어 일부 또는 전체를 검토하지 못한 파일 ${formatPathList(omittedPaths)}.`,
    );
  }
  return notices;
}

export const hasDiff = (file) => /^@@ /m.test(file?.patch ?? '');

/** 내용은 바뀌었는데 GitHub가 diff를 주지 않은 파일(너무 큰 변경) */
export function findFilesWithoutDiff(files, isExcluded) {
  return files
    .filter((file) => !hasDiff(file) && file.changes > 0 && !isExcluded(file.filename))
    .map((file) => file.filename);
}

/** 앞 커밋에서 못 본 파일을 요약 댓글에 숨겨 두었다가 다음 증분 검토에서 이어받는다. */
export function formatUnseenMarker(paths) {
  return paths.length > 0
    ? `<!-- yorijori-unseen ${[...new Set(paths)].map(encodeURIComponent).join(' ')} -->`
    : '';
}

/** 우리가 댓글 맨 끝에 붙인 표시만 읽는다. 형식이 깨진 이름은 건너뛴다. */
export function readUnseenMarker(body) {
  const match = /\n<!-- yorijori-unseen ([^\s>]+(?: [^\s>]+)*) -->\s*$/.exec(body ?? '');
  return (match?.[1].split(' ') ?? []).flatMap((name) => {
    try {
      return [decodeURIComponent(name)];
    } catch {
      return [];
    }
  });
}

export function describeScope(fileCount, chunkCount) {
  return chunkCount > 1
    ? `이 요청에는 PR 변경 중 파일 ${fileCount}개만 들어 있습니다. summary에는 이 파일들의 변경 내용만 한 문장으로 쓰세요.`
    : '';
}

/** 로그, 작업 요약, 알림에서 가릴 값. 웹훅은 쿼리를 뗀 주소와 토큰만 남아도 가린다. */
export function collectSecrets(env) {
  const secrets = [];
  for (const [name, raw] of Object.entries(env)) {
    const value = String(raw ?? '').trim();
    if (value.length < 4) continue;
    if (/^(?:ORCAROUTER_API_KEY|OPENROUTER_API_KEY|GITHUB_TOKEN)$/.test(name)) secrets.push(value);
    if (name.startsWith('DISCORD_WEBHOOK_')) {
      const [address] = value.split(/[?#]/);
      const token = address.replace(/\/+$/, '').split('/').pop();
      secrets.push(value, address, ...(token.length >= 8 ? [token] : []));
    }
  }
  return [...new Set(secrets)].sort((a, b) => b.length - a.length);
}

export function maskSecrets(text, secrets) {
  return secrets.reduce((out, secret) => out.replaceAll(secret, '[REDACTED]'), String(text ?? ''));
}

export function createSafeLogger(logger, secrets) {
  const write = (level) => (message) => logger[level](maskSecrets(message, secrets));
  return { log: write('log'), warn: write('warn') };
}

export function writeStepSummary({ env, lines, logger }) {
  const target = String(env.GITHUB_STEP_SUMMARY ?? '').trim();
  if (!target) return;
  try {
    const secrets = collectSecrets(env);
    const safe = lines.map((line) => maskSecrets(line, secrets).replace(/[\r\n]+/g, ' '));
    fs.appendFileSync(target, `${safe.join('\n')}\n`, 'utf8');
  } catch (error) {
    logger.warn(`[code-review] 작업 요약 기록 실패: ${error?.message ?? error}`);
  }
}

const SKIP_MESSAGES = {
  fork_pr: 'fork에서 온 PR은 검토하지 않습니다.',
  stale_checkout: '이 실행이 받은 커밋이 PR의 최신 커밋이 아니라서 검토하지 않았습니다.',
  superseded: '검토하는 동안 새 커밋이 올라와 이 결과는 올리지 않았습니다.',
  already_reviewed: '같은 커밋의 전체 검토 결과가 이미 있어 이 결과로 덮지 않았습니다.',
  all_models_failed: '모델 호출이 모두 실패했습니다.',
  deadline_exceeded: '제한 시간 안에 검토를 마치지 못했습니다.',
};

export const describeSkip = (reason) =>
  SKIP_MESSAGES[reason] ?? `검토를 마치지 못했습니다(${reason}).`;

/** 실패는 아니지만 결과를 올리지 않고 끝내는 실행의 이유를 작업 요약과 로그에 남긴다. */
export function skipReview({ env, logger, reason, budget }) {
  logger.warn(`[code-review] ${describeSkip(reason)}`);
  writeStepSummary({ env, logger, lines: ['### PR 코드 리뷰 생략', '', describeSkip(reason)] });
  return { status: 'skipped', reason, llmCalls: budget?.used ?? 0 };
}

/**
 * /review 명령인지 본다. 댓글이 /review로 시작하고 바로 끝나거나 빈칸, 줄바꿈이 와야 한다.
 * code-review-reply.yml의 concurrency 조건과 같아야 한다. 다르면 리뷰와 줄을 서지 않고 겹쳐 돈다.
 */
export const isReviewCommand = (body) => /^\/review(?:[ \r\n]|$)/i.test(body ?? '');

/** 검토를 시작하면 안 되는 PR인지 본다. draft는 자동 검토만 워크플로에서 막고, 팀원의 /review는 허용한다. */
export function findStartBlocker({ pr, repository, checkoutSha }) {
  const isFork = pr.head?.repo !== undefined && pr.head.repo?.full_name !== repository;
  if (isFork) return 'fork_pr';
  return checkoutSha && checkoutSha !== pr.head?.sha ? 'stale_checkout' : null;
}

export const explainFailure = (failures, deadline) =>
  deadline.isExpired() || (failures.length > 0 && failures.every((f) => f.kind === 'timeout'))
    ? 'deadline_exceeded'
    : 'all_models_failed';
