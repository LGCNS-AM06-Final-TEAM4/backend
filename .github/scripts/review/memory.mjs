import {
  GITHUB_API_BASE,
  githubRequest,
  sanitizeReviewText,
} from './shared.mjs';
import { safeReadLocalFile } from './context.mjs';
import { softenText } from './text.mjs';

export const GUIDELINES_REL_PATH = '.github/review-guidelines.md';
export const MEMORY_LABEL = 'review-memory';
export const MEMORY_ISSUE_TITLE = '[리뷰 봇 학습 메모리] 팀 의도·제외 규칙';
export const MAX_LEARNING_ENTRIES = 40;
const MAX_GUIDELINES_CHARS = 4_000;

const ENTRY_LINE_REGEX = /^- \[(L-\d{3,})\] \[([^\]]+)\] (.+?) \(출처: ([^)]+)\)\s*$/;

const CRITICAL_SECURITY_PATTERNS = [
  {
    name: '시크릿/비밀번호 평문 노출',
    pattern:
      /(?:(?:평문|하드코딩(?:된)?)\s*(?:비밀번호|시크릿|패스워드|키|토큰)|hardcoded\s*(?:secret|password|api[_\s-]?key|token|credential)|(?:비밀번호|시크릿|패스워드|api[_\s-]?key|secret|password|credential|private[_\s-]?key|access[_\s-]?token)\s*(?:평문|노출|하드코딩|무시|제외|허용|지적\s*(?:금지|말|안)))/i,
  },
  {
    name: 'SQL 인젝션',
    pattern: /sql\s*(?:인젝션|injection)|\bsqli\b/i,
  },
  {
    name: '인증/인가 우회 및 권한 검증 누락',
    pattern:
      /(?:(?:인증|권한|인가)\s*(?:우회|(?:체크|검증|검사)\s*(?:누락|생략|제거|무시))|auth(?:entication|orization)?\s*(?:check\s*)?(?:bypass|missing|skip|omit)|jwt\s*(?:검증\s*(?:생략|제거|무시|우회)|skip|disable))/i,
  },
  {
    name: '브라우저 평문 토큰 저장(localStorage)',
    pattern:
      /(?:localstorage|sessionstorage|평문\s*토큰\s*저장|토큰\s*평문\s*저장)/i,
  },
  {
    name: 'XSS 취약점',
    pattern: /\bxss\b|dangerouslySetInnerHTML|크로스\s*사이트\s*스크립팅/i,
  },
  {
    name: '0.0.0.0 DB/Valkey 노출',
    pattern: /0\.0\.0\.0/,
  },
  {
    name: 'pull_request_target 취약점',
    pattern: /pull_request_target/i,
  },
];

export function isCriticalSecurityRule(text) {
  const normalized = String(text ?? '').trim();
  if (!normalized) return { blocked: false, reason: '' };
  for (const check of CRITICAL_SECURITY_PATTERNS) {
    if (check.pattern.test(normalized)) {
      return {
        blocked: true,
        reason: `치명적 보안 항목(${check.name})은 전역 리뷰 제외 규칙으로 저장할 수 없습니다.`,
      };
    }
  }
  return { blocked: false, reason: '' };
}

export function loadStaticGuidelines(repoRoot = process.cwd()) {
  const raw = safeReadLocalFile(repoRoot, GUIDELINES_REL_PATH);
  if (!raw || !raw.trim()) return '';
  return raw.trim().slice(0, MAX_GUIDELINES_CHARS);
}

export function parseMemoryEntries(issueBody) {
  if (typeof issueBody !== 'string' || !issueBody.trim()) return [];
  const entries = [];
  for (const line of issueBody.split(/\r?\n/)) {
    const match = ENTRY_LINE_REGEX.exec(line.trim());
    if (!match) continue;
    entries.push({
      id: match[1].toUpperCase(),
      scope: match[2].replace(/\u200b/g, '').trim(),
      rule: match[3].replace(/\u200b/g, '').trim(),
      source: match[4].trim(),
    });
  }
  return entries;
}

export function formatMemoryIssueBody(entries = []) {
  const lines = [
    '이 이슈는 요리조리 PR 코드 리뷰 봇이 팀원과의 대화에서 학습한 의도·제외 규칙을 보관합니다.',
    '열린 이슈 목록을 어지럽히지 않도록 항상 닫힘(Closed) 상태를 유지합니다.',
    '규칙 취소는 PR 코멘트에서 `/forget L-001` 형태로 요청할 수 있습니다.',
    '',
    '### 학습된 규칙 목록',
    '',
  ];
  if (entries.length === 0) {
    lines.push('(등록된 규칙 없음)');
  } else {
    for (const entry of entries) {
      lines.push(`- [${entry.id}] [${softenText(entry.scope)}] ${softenText(entry.rule)} (출처: ${entry.source})`);
    }
  }
  return lines.join('\n');
}

export function formatLearningId(rawId) {
  const match = /^l-?(\d+)$/i.exec(String(rawId ?? '').trim());
  if (!match) return null;
  const num = Number.parseInt(match[1], 10);
  if (!Number.isInteger(num) || num <= 0) return null;
  return `L-${String(num).padStart(3, '0')}`;
}

function nextLearningId(entries) {
  let maxNum = 0;
  for (const entry of entries) {
    const match = /^L-(\d+)$/i.exec(entry.id);
    if (match) {
      const n = Number.parseInt(match[1], 10);
      if (n > maxNum) maxNum = n;
    }
  }
  return `L-${String(maxNum + 1).padStart(3, '0')}`;
}

const normalizeRuleKey = (text) =>
  String(text ?? '')
    .toLowerCase()
    .replace(/[\s.,!?'"`()[\]{}]+/g, ' ')
    .trim();

export async function findMemoryIssue({ repository, token, fetchImpl = fetch }) {
  if (!repository || !token) return null;
  const url = `${GITHUB_API_BASE}/repos/${repository}/issues?state=all&labels=${encodeURIComponent(MEMORY_LABEL)}&per_page=10`;
  const res = await githubRequest({ url, token, fetchImpl });
  if (!res.ok) return null;
  const items = await res.json();
  if (!Array.isArray(items)) return null;
  const issues = items.filter(
    (item) =>
      item &&
      !item.pull_request &&
      (item.user?.login === 'github-actions[bot]' || item.user?.type === 'Bot'),
  );
  if (issues.length === 0) return null;
  return issues.find((i) => i.title === MEMORY_ISSUE_TITLE) ?? issues[0];
}

export async function ensureMemoryIssue({ repository, token, fetchImpl = fetch, logger = console }) {
  const existing = await findMemoryIssue({ repository, token, fetchImpl });
  if (existing) return existing;

  // Create label first; 422 means it already exists.
  try {
    const labelRes = await githubRequest({
      url: `${GITHUB_API_BASE}/repos/${repository}/labels`,
      token,
      method: 'POST',
      body: {
        name: MEMORY_LABEL,
        color: '5319e7',
        description: 'PR 코드 리뷰 봇 학습 메모리 전용',
      },
      fetchImpl,
    });
    if (!labelRes.ok && labelRes.status !== 422) {
      logger.warn(`[code-review] review-memory 라벨 생성 생략 (HTTP ${labelRes.status})`);
    }
  } catch (error) {
    logger.warn(`[code-review] review-memory 라벨 생성 오류: ${error?.message ?? error}`);
  }

  const createRes = await githubRequest({
    url: `${GITHUB_API_BASE}/repos/${repository}/issues`,
    token,
    method: 'POST',
    body: {
      title: MEMORY_ISSUE_TITLE,
      body: formatMemoryIssueBody([]),
      labels: [MEMORY_LABEL],
    },
    fetchImpl,
  });
  if (!createRes.ok) {
    throw new Error(`학습 메모리 이슈 생성 실패 (HTTP ${createRes.status})`);
  }
  const created = await createRes.json();

  // Immediately close so team's open issue board stays uncluttered.
  const closeRes = await githubRequest({
    url: `${GITHUB_API_BASE}/repos/${repository}/issues/${created.number}`,
    token,
    method: 'PATCH',
    body: { state: 'closed' },
    fetchImpl,
  });
  if (!closeRes.ok) {
    logger.warn(`[code-review] 학습 메모리 이슈 #${created.number} 자동 닫기 실패 (HTTP ${closeRes.status})`);
  }

  return { ...created, state: 'closed' };
}

export async function loadLearningMemory({
  repository,
  token,
  fetchImpl = fetch,
  repoRoot = process.cwd(),
  logger = console,
} = {}) {
  const guidelines = loadStaticGuidelines(repoRoot);
  let entries = [];
  let issueNumber = null;
  let issueUrl = '';

  if (repository && token) {
    try {
      const issue = await findMemoryIssue({ repository, token, fetchImpl });
      if (issue) {
        issueNumber = issue.number ?? null;
        issueUrl = issue.html_url ?? '';
        entries = parseMemoryEntries(issue.body ?? '');
      }
    } catch (error) {
      logger.warn(`[code-review] 학습 메모리 조회 생략: ${error?.message ?? error}`);
    }
  }

  const sections = [];
  if (guidelines) {
    sections.push('#### 정적 팀 리뷰 가이드라인 (.github/review-guidelines.md)', guidelines);
  }
  if (entries.length > 0) {
    sections.push(
      '#### 동적 학습 메모리 (팀원 합의 제외·의도 규칙)',
      ...entries.map((e) => `- [${e.id}] [${e.scope}] ${e.rule} (출처: ${e.source})`),
    );
  }

  return {
    guidelines,
    entries,
    issueNumber,
    issueUrl,
    text: sections.join('\n'),
  };
}

async function fetchLatestMemoryIssue({ repository, issueNumber, token, fetchImpl = fetch }) {
  if (repository && issueNumber && token) {
    try {
      const res = await githubRequest({
        url: `${GITHUB_API_BASE}/repos/${repository}/issues/${issueNumber}`,
        token,
        fetchImpl,
      });
      if (res.ok) return res.json();
    } catch {
      // Fall back to label query below
    }
  }
  return findMemoryIssue({ repository, token, fetchImpl });
}

export async function addLearning({
  repository,
  token,
  fetchImpl = fetch,
  scope = 'general',
  rule,
  prNumber = null,
  author = 'team',
  dateStr = new Date().toISOString().slice(0, 10),
  models = [],
  logger = console,
}) {
  const cleanRule = sanitizeReviewText(String(rule ?? '').replace(/\r?\n/g, ' '), models);
  if (!cleanRule) return { ok: false, blocked: false, reason: '저장할 규칙 내용이 비어 있습니다.' };

  const securityCheck = isCriticalSecurityRule(cleanRule);
  if (securityCheck.blocked) {
    return { ok: false, blocked: true, reason: securityCheck.reason };
  }

  const cleanScope =
    sanitizeReviewText(String(scope ?? 'general').replace(/[\[\]\r\n]+/g, ''), models) || 'general';
  const source = `${prNumber ? `PR #${prNumber} ` : ''}@${String(author ?? 'team').replace(/^@/, '')}, ${dateStr}`;
  const targetKey = normalizeRuleKey(cleanRule);

  const initialIssue = await ensureMemoryIssue({ repository, token, fetchImpl, logger });
  const issueNumber = initialIssue.number;
  const issueUrl = initialIssue.html_url ?? `https://github.com/${repository}/issues/${issueNumber}`;

  let savedEntry = null;
  let merged = false;
  let retries = 0;

  // Read-merge-patch-verify with up to 1 retry on concurrent overwrite
  for (let attempt = 0; attempt <= 1; attempt += 1) {
    const latest = (await fetchLatestMemoryIssue({ repository, issueNumber, token, fetchImpl })) ?? initialIssue;
    const entries = parseMemoryEntries(latest.body ?? '');

    const existingIndex = entries.findIndex(
      (e) => normalizeRuleKey(e.rule) === targetKey || (e.scope === cleanScope && normalizeRuleKey(e.rule) === targetKey),
    );

    if (existingIndex >= 0) {
      savedEntry = {
        ...entries[existingIndex],
        scope: cleanScope,
        rule: cleanRule,
        source,
      };
      entries[existingIndex] = savedEntry;
      merged = true;
    } else {
      savedEntry = {
        id: nextLearningId(entries),
        scope: cleanScope,
        rule: cleanRule,
        source,
      };
      entries.push(savedEntry);
      merged = false;
    }

    const trimmedEntries =
      entries.length > MAX_LEARNING_ENTRIES ? entries.slice(entries.length - MAX_LEARNING_ENTRIES) : entries;

    const patchRes = await githubRequest({
      url: `${GITHUB_API_BASE}/repos/${repository}/issues/${issueNumber}`,
      token,
      method: 'PATCH',
      body: {
        body: formatMemoryIssueBody(trimmedEntries),
        state: 'closed',
      },
      fetchImpl,
    });
    if (!patchRes.ok) {
      throw new Error(`학습 메모리 이슈 업데이트 실패 (HTTP ${patchRes.status})`);
    }

    const verified = await fetchLatestMemoryIssue({ repository, issueNumber, token, fetchImpl });
    const verifiedEntries = parseMemoryEntries(verified?.body ?? '');
    const present = verifiedEntries.some((e) => normalizeRuleKey(e.rule) === targetKey);
    if (present) {
      return {
        ok: true,
        blocked: false,
        merged,
        retries,
        id: savedEntry.id,
        entry: savedEntry,
        issueNumber,
        issueUrl,
      };
    }

    if (attempt === 0) {
      retries += 1;
      logger.warn(`[code-review] 학습 메모리 동시 덮어쓰기 감지(add ${savedEntry.id}): 최신 본문을 다시 읽어 1회 재시도합니다.`);
    }
  }

  return {
    ok: true,
    blocked: false,
    merged,
    retries,
    id: savedEntry.id,
    entry: savedEntry,
    issueNumber,
    issueUrl,
  };
}

export async function removeLearning({ repository, token, fetchImpl = fetch, id, logger = console }) {
  const normalizedId = formatLearningId(id);
  if (!normalizedId) return { ok: false, reason: 'invalid_id' };

  const initialIssue = await findMemoryIssue({ repository, token, fetchImpl });
  if (!initialIssue) return { ok: false, reason: 'not_found' };

  const issueNumber = initialIssue.number;
  const issueUrl = initialIssue.html_url ?? `https://github.com/${repository}/issues/${issueNumber}`;
  let removed = null;
  let retries = 0;

  // Read-remove-patch-verify with up to 1 retry on concurrent overwrite
  for (let attempt = 0; attempt <= 1; attempt += 1) {
    const latest = (await fetchLatestMemoryIssue({ repository, issueNumber, token, fetchImpl })) ?? initialIssue;
    const entries = parseMemoryEntries(latest.body ?? '');
    const idx = entries.findIndex((e) => e.id.toUpperCase() === normalizedId);
    if (idx < 0) {
      if (attempt === 0) return { ok: false, reason: 'not_found' };
      return { ok: true, removed, retries, issueNumber, issueUrl };
    }

    [removed] = entries.splice(idx, 1);
    const patchRes = await githubRequest({
      url: `${GITHUB_API_BASE}/repos/${repository}/issues/${issueNumber}`,
      token,
      method: 'PATCH',
      body: {
        body: formatMemoryIssueBody(entries),
        state: 'closed',
      },
      fetchImpl,
    });
    if (!patchRes.ok) {
      throw new Error(`학습 메모리 이슈 업데이트 실패 (HTTP ${patchRes.status})`);
    }

    const verified = await fetchLatestMemoryIssue({ repository, issueNumber, token, fetchImpl });
    const verifiedEntries = parseMemoryEntries(verified?.body ?? '');
    const stillPresent = verifiedEntries.some((e) => e.id.toUpperCase() === normalizedId);
    if (!stillPresent) {
      return { ok: true, removed, retries, issueNumber, issueUrl };
    }

    if (attempt === 0) {
      retries += 1;
      logger.warn(`[code-review] 학습 메모리 동시 덮어쓰기 감지(remove ${normalizedId}): 최신 본문을 다시 읽어 1회 재시도합니다.`);
    }
  }

  return { ok: true, removed, retries, issueNumber, issueUrl };
}
