import { createCallBudget } from './core.mjs';

export const ORCAROUTER_API_URL = 'https://api.orcarouter.ai/v1/chat/completions';
export const OPENROUTER_API_URL = 'https://openrouter.ai/api/v1/chat/completions';
export const GITHUB_API_BASE = 'https://api.github.com';
export const GITHUB_GRAPHQL_URL = 'https://api.github.com/graphql';

export const DEFAULT_ORCAROUTER_MODELS = [
  'deepseek/deepseek-v4.1-flash-1214-free',
];

export const DEFAULT_MODELS = [
  'z-ai/glm-5.3:free',
  'nvidia/nemotron-3-ultra-550b-a55b:free',
  'google/gemma-4-31b-it:free',
];

export const REVIEW_MARKER = '<!-- yorijori-code-review -->';
export const REVIEW_MARKER_PREFIX = '<!-- yorijori-code-review';
export const REPLY_MARKER = '<!-- yorijori-review-reply -->';

export const MAX_DIFF_CHARS = 100_000;
export const COMPACT_DIFF_CHARS = 35_000;
export const MAX_SUGGESTION_LINES = 10;
export const REQUEST_TIMEOUT_MS = 150_000;
export const GLOBAL_DEADLINE_MS = 480_000;

const MAX_GITHUB_PAGES = 30;
const ALLOWED_VERDICTS = new Set(['머지 가능', '수정 후 머지 권장', '필수 수정 필요']);

const AI_ATTR_PATTERNS = [
  new RegExp(`${['Co', 'Authored', 'By'].join('-')}[^\\n]*`, 'gi'),
  new RegExp(`${['Generated', 'with'].join(' ')}[^\\n]*`, 'gi'),
  /\u{1F916}/gu,
];

const BUILTIN_MODEL_PATTERN =
  /\b(?:(?:deepseek\/|z-ai\/|nvidia\/|google\/)?(?:deepseek(?:-[\w.-]+)?|glm-5\.3|nemotron(?:-[\w.-]+)?|gemma(?:-[\w.-]+)?)(?:[:-]free)?|(?:orcarouter|openrouter)\/free)\b/gi;

export const defaultSleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

export function createDeadline(deadlineMs = GLOBAL_DEADLINE_MS, nowFn = Date.now) {
  const startedAt = nowFn();
  const limit = Number.isFinite(deadlineMs) && deadlineMs > 0 ? deadlineMs : GLOBAL_DEADLINE_MS;
  return {
    remainingMs() {
      return Math.max(0, limit - (nowFn() - startedAt));
    },
    isExpired() {
      return this.remainingMs() <= 0;
    },
    capTimeout(requestedMs = REQUEST_TIMEOUT_MS) {
      return Math.min(requestedMs, this.remainingMs());
    },
  };
}

export function isFreeModelId(modelId) {
  if (typeof modelId !== 'string') return false;
  const normalized = modelId.trim().toLowerCase();
  if (!normalized || /\s/.test(normalized)) return false;
  if (normalized === 'orcarouter/free' || normalized === 'openrouter/free') return true;
  return /(?:^|\/)[^/:]+(?:-free|:free)$/.test(normalized) && !/(?:^|\/)(?:-free|:free)$/.test(normalized);
}

export function filterFreeModels(models, logger = console, providerLabel = '') {
  if (!Array.isArray(models)) return [];
  const allowed = [];
  const prefix = providerLabel ? `[code-review] (${providerLabel}) ` : '[code-review] ';
  for (const rawModel of models) {
    const model = typeof rawModel === 'string' ? rawModel.trim() : '';
    if (!model) continue;
    if (isFreeModelId(model)) {
      allowed.push(model);
    } else {
      logger.warn(`${prefix}과금 차단 가드: 무료 모델이 아니므로 제외합니다 (${model})`);
    }
  }
  return allowed;
}

export function parseModels(rawModels, fallbackModels = DEFAULT_MODELS) {
  if (typeof rawModels !== 'string' || !rawModels.trim()) return [...fallbackModels];
  const parsed = rawModels.split(',').map((m) => m.trim()).filter(Boolean);
  return parsed.length > 0 ? parsed : [...fallbackModels];
}

export function resolveProviders({ env = process.env, repository = '', logger = console } = {}) {
  const orcaRouterKey = String(env.ORCAROUTER_API_KEY ?? '').trim();
  const openRouterKey = String(env.OPENROUTER_API_KEY ?? '').trim();
  const allowFallback = String(env.ALLOW_FALLBACK_PROVIDER ?? '').trim().toLowerCase() === 'true';

  const providers = [];
  if (orcaRouterKey) {
    providers.push({
      name: 'orcarouter',
      apiUrl: ORCAROUTER_API_URL,
      apiKey: orcaRouterKey,
      models: filterFreeModels(parseModels(env.ORCAROUTER_MODELS, DEFAULT_ORCAROUTER_MODELS), logger, 'orcarouter'),
      extraHeaders: {},
    });
  }

  if (openRouterKey && allowFallback) {
    providers.push({
      name: 'openrouter',
      apiUrl: OPENROUTER_API_URL,
      apiKey: openRouterKey,
      models: filterFreeModels(parseModels(env.REVIEW_MODELS, DEFAULT_MODELS), logger, 'openrouter'),
      extraHeaders: {
        'HTTP-Referer': `https://github.com/${repository}`,
        'X-Title': 'Yorijori Code Review',
      },
    });
  } else if (openRouterKey && !allowFallback) {
    logger.log('[code-review] 품질 보호 가드: ALLOW_FALLBACK_PROVIDER=true가 아니므로 OpenRouter 폴백을 비활성화합니다.');
  }

  return { providers, orcaRouterKey, openRouterKey };
}

export function parseRetryAfterSeconds(headerValue) {
  if (typeof headerValue !== 'string') return null;
  const trimmed = headerValue.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const seconds = Number.parseInt(trimmed, 10);
  return seconds >= 1 && seconds <= 5 ? seconds : null;
}

export function escapeUntrustedTag(text) {
  return String(text ?? '').replace(/<(\s*\/?\s*untrusted_pr_data\b[^>]*)>/gi, '&lt;$1&gt;');
}

export function escapeHtmlAngles(text) {
  return String(text ?? '').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}

export function redactSecrets(message, secrets = []) {
  return secrets.filter(Boolean).reduce((acc, s) => acc.split(s).join('[REDACTED]'), String(message ?? ''));
}

const escapeRegExp = (value) => value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

function collectModelTokens(models = DEFAULT_MODELS) {
  const modelTokens = new Set();
  for (const model of [...DEFAULT_ORCAROUTER_MODELS, 'orcarouter/free', ...DEFAULT_MODELS, ...(models ?? [])]) {
    if (typeof model !== 'string' || !model.trim()) continue;
    const trimmed = model.trim();
    const withoutTag = trimmed.replace(/:[^:]+$/, '');
    const shortName = withoutTag.split('/').pop();
    modelTokens.add(trimmed);
    modelTokens.add(withoutTag);
    if (shortName && shortName.length >= 4 && shortName.toLowerCase() !== 'free') {
      modelTokens.add(shortName);
    }
  }
  return [...modelTokens].sort((a, b) => b.length - a.length);
}

export function sanitizeReviewText(text, models = DEFAULT_MODELS) {
  if (typeof text !== 'string') return '';
  let cleaned = text.replace(/\s*\u2014\s*/g, ' - ');
  for (const pattern of AI_ATTR_PATTERNS) cleaned = cleaned.replace(pattern, '');
  cleaned = cleaned.replace(BUILTIN_MODEL_PATTERN, '');

  for (const token of collectModelTokens(models)) {
    cleaned = cleaned.replace(new RegExp(escapeRegExp(token), 'gi'), '');
  }

  return cleaned.replace(/(?<=\S) {2,}/g, ' ').replace(/[ \t]+$/gm, '').replace(/\n{3,}/g, '\n\n').trim();
}

export function sanitizeCodeText(code, models = DEFAULT_MODELS) {
  if (typeof code !== 'string') return '';
  let cleaned = code.replace(/\u2014/g, '-');
  for (const pattern of AI_ATTR_PATTERNS) cleaned = cleaned.replace(pattern, '');
  cleaned = cleaned.replace(BUILTIN_MODEL_PATTERN, '');

  for (const token of collectModelTokens(models)) {
    cleaned = cleaned.replace(new RegExp(escapeRegExp(token), 'gi'), '');
  }

  return cleaned.trim() ? cleaned : '';
}

export const isCodeMutatedBySanitize = (rawNormalized, sanitized) =>
  Boolean(rawNormalized) && rawNormalized.replace(/[ \t]+$/gm, '') !== sanitized.replace(/[ \t]+$/gm, '');

export function normalizeRepoPath(value) {
  if (typeof value !== 'string') return '';
  return value.trim().replace(/\\/g, '/').replace(/^\.\//, '');
}

export function normalizeLine(value) {
  if (typeof value === 'number' && Number.isInteger(value) && value > 0) return value;
  if (typeof value === 'string' && /^\d+$/.test(value.trim())) {
    const parsed = Number.parseInt(value.trim(), 10);
    return parsed > 0 ? parsed : null;
  }
  return null;
}

export function normalizeScore(value) {
  if (value === null || value === undefined || typeof value === 'boolean') return null;
  if (typeof value === 'string' && !value.trim()) return null;
  const num = typeof value === 'number' ? value : Number(String(value).trim());
  if (!Number.isFinite(num)) return null;
  return Math.min(10, Math.max(1, Math.round(num)));
}

export function normalizeVerdict(value) {
  if (typeof value !== 'string') return null;
  const trimmed = value.trim();
  return ALLOWED_VERDICTS.has(trimmed) ? trimmed : null;
}

export function normalizeHighlights(rawHighlights) {
  if (!Array.isArray(rawHighlights)) return [];
  const entries = [];
  for (const item of rawHighlights) {
    if (typeof item !== 'string') continue;
    const trimmed = item.trim();
    if (trimmed) entries.push(trimmed);
    if (entries.length >= 2) break;
  }
  return entries;
}

export function normalizeWalkthrough(rawWalkthrough) {
  if (!Array.isArray(rawWalkthrough)) return [];
  const entries = [];
  for (const item of rawWalkthrough) {
    if (!item || typeof item !== 'object') continue;
    const filePath = normalizeRepoPath(item.path);
    const summary = typeof item.summary === 'string' ? item.summary.trim() : '';
    if (filePath && summary) entries.push({ path: filePath, summary });
  }
  return entries;
}

export function normalizeSuggestedCode(raw) {
  if (typeof raw !== 'string') return '';
  const normalized = raw.replace(/\r\n?/g, '\n');
  if (!normalized.trim()) return '';

  const trimmedBlankEdges = normalized.replace(/^(?:[ \t]*\n)+/, '').replace(/(?:\n[ \t]*)+$/, '');
  const lines = trimmedBlankEdges.split('\n');
  const openMatch = /^[ \t]*(`{3,}|~{3,})[^\n]*$/.exec(lines[0]);
  const closeMatch = lines.length >= 2 ? /^[ \t]*(`{3,}|~{3,})[ \t]*$/.exec(lines[lines.length - 1]) : null;
  if (
    openMatch &&
    closeMatch &&
    openMatch[1][0] === closeMatch[1][0] &&
    closeMatch[1].length >= openMatch[1].length
  ) {
    const fenceChar = openMatch[1][0];
    const fenceLen = openMatch[1].length;
    const innerLines = lines.slice(1, -1);
    const hasInnerClosingFence = innerLines.some((line) => {
      const m = /^[ \t]*(`{3,}|~{3,})[ \t]*$/.exec(line);
      return Boolean(m && m[1][0] === fenceChar && m[1].length >= fenceLen);
    });
    if (!hasInnerClosingFence) {
      const unwrapped = innerLines.join('\n');
      return unwrapped.trim() ? unwrapped : '';
    }
  }

  return normalized.replace(/\n$/, '');
}

export function hasPlaceholderCode(code) {
  if (typeof code !== 'string' || !code) return false;
  const patterns = [
    /^\s*\.{3}\s*$/m,
    /(?:\/\/|#|\/\*|--|<!--)\s*\.{3}/,
    /(?:\/\/|#|\/\*|--)\s*[([]?\s*(?:기존|나머지|생략|중략|이하\s*생략|unchanged|omitted|rest\s+of)/i,
  ];
  return patterns.some((pattern) => pattern.test(code));
}

export function isNoOpSuggestion(originalCode, suggestedCode) {
  if (typeof originalCode !== 'string' || typeof suggestedCode !== 'string') return false;
  const normalize = (value) =>
    value
      .replace(/\r\n?/g, '\n')
      .split('\n')
      .map((line) => line.trim())
      .join('\n')
      .trim();
  return normalize(originalCode) === normalize(suggestedCode);
}

export function extractBalancedJsonObjects(text) {
  const objects = [];
  let start = -1;
  let depth = 0;
  let inString = false;
  let escaped = false;

  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    if (inString) {
      if (escaped) escaped = false;
      else if (ch === '\\') escaped = true;
      else if (ch === '"') inString = false;
      continue;
    }
    if (ch === '"') inString = true;
    else if (ch === '{') {
      if (depth === 0) start = i;
      depth += 1;
    } else if (ch === '}' && depth > 0) {
      depth -= 1;
      if (depth === 0 && start !== -1) {
        objects.push(text.slice(start, i + 1));
        start = -1;
      }
    }
  }
  return objects;
}

export function extractJsonFromText(rawText, validator) {
  if (typeof rawText !== 'string' || !rawText.trim()) throw new Error('모델 응답이 비어 있습니다.');
  const trimmed = rawText.trim();
  const candidates = [trimmed];

  for (const match of trimmed.matchAll(/```(?:json)?\s*([\s\S]*?)```/gi)) {
    if (match[1]?.trim()) candidates.push(match[1].trim());
  }
  candidates.push(...extractBalancedJsonObjects(trimmed));

  let lastError = new Error('유효한 JSON 객체를 찾지 못했습니다.');
  for (const candidate of candidates) {
    try {
      const parsed = JSON.parse(candidate);
      return typeof validator === 'function' ? validator(parsed) : parsed;
    } catch (err) {
      lastError = err;
    }
  }
  throw lastError;
}

export function extractMessageContent(data) {
  const content = data?.choices?.[0]?.message?.content;
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) return content.map((p) => (typeof p?.text === 'string' ? p.text : '')).join('\n');
  return '';
}

export function isPromptLengthError(status, errorText) {
  if (status === 401 || status === 403 || status === 429) return false;
  if (status === 400 || status === 413) return true;
  return /prompt|context|length|limit|too large/i.test(String(errorText ?? ''));
}

export async function callLlmJson({
  providers = [],
  systemPrompt,
  userPrompt,
  compactUserPrompt = null,
  buildCompactPrompt = null,
  parseResponse,
  fetchImpl = fetch,
  sleepImpl = defaultSleep,
  timeoutMs = REQUEST_TIMEOUT_MS,
  deadline = null,
  logger = console,
  secretsToRedact = [],
  temperature = 0.1,
  label = 'code-review',
  failureEvents = null,
  budget = createCallBudget(),
}) {
  const allSecrets = [...new Set([...(secretsToRedact ?? []), ...providers.map((p) => p?.apiKey)].filter(Boolean))];
  const allModels = [
    ...DEFAULT_ORCAROUTER_MODELS,
    ...DEFAULT_MODELS,
    ...providers.flatMap((p) => (Array.isArray(p?.models) ? p.models : [])),
  ];
  const recordFailure = (entry) => {
    if (Array.isArray(failureEvents)) failureEvents.push(entry);
  };

  for (const provider of providers) {
    if (!provider?.apiKey || !provider?.apiUrl) continue;
    const providerName = provider.name || provider.apiUrl;
    const freeModels = filterFreeModels(provider.models, logger, providerName);

    for (let i = 0; i < freeModels.length; i += 1) {
      const model = freeModels[i];
      let currentPrompt = userPrompt;
      const mayRetry = budget.trackRetries();

      while (true) {
        if (deadline?.isExpired()) {
          logger.warn(`[${label}] 전역 실행 예산(${GLOBAL_DEADLINE_MS}ms)이 소진되어 LLM 호출을 중단합니다.`);
          recordFailure({ provider: providerName, model, status: null, reason: '전역 실행 예산 초과' });
          return null;
        }
        const effectiveTimeout = deadline ? deadline.capTimeout(timeoutMs) : timeoutMs;
        if (effectiveTimeout <= 0) {
          logger.warn(`[${label}] 잔여 실행 시간이 없어 LLM 호출을 중단합니다.`);
          recordFailure({ provider: providerName, model, status: null, reason: '잔여 실행 시간 부족' });
          return null;
        }

        if (!budget.take()) {
          recordFailure({ provider: providerName, model, status: null, reason: 'PR당 호출 상한 도달' });
          return null;
        }

        let outputCut = false;
        try {
          const response = await fetchImpl(provider.apiUrl, {
            method: 'POST',
            headers: {
              Authorization: `Bearer ${provider.apiKey}`,
              'Content-Type': 'application/json',
              ...(provider.extraHeaders ?? {}),
            },
            body: JSON.stringify({
              model,
              temperature,
              messages: [
                { role: 'system', content: systemPrompt },
                { role: 'user', content: currentPrompt },
              ],
            }),
            signal: AbortSignal.timeout(effectiveTimeout),
          });

          if (!response.ok) {
            const rawErrorText = await response.text();
            const snippet = redactSecrets(rawErrorText, allSecrets).slice(0, 200);

            if (response.status === 429) {
              const retryAfterSec = parseRetryAfterSeconds(response.headers?.get?.('retry-after'));
              const canWait = retryAfterSec !== null && (!deadline || deadline.remainingMs() > retryAfterSec * 1000);
              if (canWait && mayRetry('rate_limit')) {
                logger.warn(`[${label}] 429 응답 (${providerName}, ${model}): ${retryAfterSec}초 대기 후 1회 재시도합니다.`);
                await sleepImpl(retryAfterSec * 1000);
                continue;
              }
            }

            if (isPromptLengthError(response.status, rawErrorText)) {
              const nextPrompt = typeof buildCompactPrompt === 'function' ? buildCompactPrompt() : compactUserPrompt;
              if (typeof nextPrompt === 'string' && nextPrompt.trim() && nextPrompt !== currentPrompt && mayRetry('compact')) {
                currentPrompt = nextPrompt;
                logger.warn(
                  `[${label}] 프롬프트 길이 초과 감지 (${providerName}, ${model}, HTTP ${response.status}): diff를 축약해 1회 재시도합니다. ${snippet}`,
                );
                continue;
              }
            }

            logger.warn(
              `[${label}] 모델 호출 실패 (${providerName} ${i + 1}/${freeModels.length}, ${model}): HTTP ${response.status} ${snippet}`,
            );
            recordFailure({
              provider: providerName,
              model,
              status: response.status,
              reason: snippet ? `HTTP ${response.status}: ${snippet}` : `HTTP ${response.status}`,
              kind: isPromptLengthError(response.status, rawErrorText) ? 'length' : 'other',
            });
            break;
          }

          const payload = await response.json();
          outputCut = payload?.choices?.[0]?.finish_reason === 'length';
          const content = extractMessageContent(payload);
          const data = typeof parseResponse === 'function' ? parseResponse(content, allModels) : content;
          logger.log(`[${label}] 응답 생성 성공 (provider: ${providerName}, model: ${model})`);
          return { provider: providerName, model, data, usedCompactDiff: currentPrompt !== userPrompt };
        } catch (error) {
          const safeReason = redactSecrets(error?.message ?? error, allSecrets).slice(0, 200);
          logger.warn(
            `[${label}] 모델 처리 오류 (${providerName} ${i + 1}/${freeModels.length}, ${model}): ${safeReason}`,
          );
          recordFailure({
            provider: providerName,
            model,
            status: null,
            reason: safeReason || '알 수 없는 오류',
            kind: error?.name === 'TimeoutError' ? 'timeout' : outputCut ? 'length' : 'other',
          });
          break;
        }
      }
    }
  }

  logger.warn(`[${label}] 모든 리뷰 모델 호출에 실패했습니다.`);
  return null;
}

export async function githubRequest({ url, token, method = 'GET', body, fetchImpl = fetch, timeoutMs = 30_000 }) {
  const headers = {
    Authorization: `Bearer ${token}`,
    Accept: 'application/vnd.github+json',
    'X-GitHub-Api-Version': '2022-11-28',
    'User-Agent': 'yorijori-code-review',
    ...(body !== undefined ? { 'Content-Type': 'application/json' } : {}),
  };
  return fetchImpl(url, {
    method,
    headers,
    ...(body !== undefined ? { body: JSON.stringify(body) } : {}),
    signal: AbortSignal.timeout(timeoutMs),
  });
}

export async function fetchAllGithubPages({ baseUrl, token, fetchImpl = fetch }) {
  const results = [];
  for (let page = 1; page <= MAX_GITHUB_PAGES; page += 1) {
    const url = `${baseUrl}${baseUrl.includes('?') ? '&' : '?'}per_page=100&page=${page}`;
    const res = await githubRequest({ url, token, fetchImpl });
    if (!res.ok) throw new Error(`GitHub API 요청 실패 (${res.status}): ${baseUrl}`);
    const items = await res.json();
    if (!Array.isArray(items) || items.length === 0) break;
    results.push(...items);
    if (items.length < 100) break;
  }
  return results;
}

export async function githubGraphql({ query, variables = {}, token, fetchImpl = fetch, timeoutMs = 30_000 }) {
  const res = await githubRequest({
    url: GITHUB_GRAPHQL_URL,
    token,
    method: 'POST',
    body: { query, variables },
    fetchImpl,
    timeoutMs,
  });
  if (!res.ok) throw new Error(`GitHub GraphQL 요청 실패 (${res.status})`);
  const payload = await res.json();
  if (Array.isArray(payload?.errors) && payload.errors.length > 0) {
    throw new Error(`GitHub GraphQL 오류: ${payload.errors[0]?.message ?? 'unknown'}`);
  }
  return payload?.data ?? null;
}

export async function addCommentReaction({
  repository,
  commentId,
  content = '+1',
  isReviewComment = false,
  token,
  fetchImpl = fetch,
}) {
  const endpoint = isReviewComment
    ? `${GITHUB_API_BASE}/repos/${repository}/pulls/comments/${commentId}/reactions`
    : `${GITHUB_API_BASE}/repos/${repository}/issues/comments/${commentId}/reactions`;
  const res = await githubRequest({
    url: endpoint,
    token,
    method: 'POST',
    body: { content },
    fetchImpl,
  });
  return { ok: res.ok, status: res.status };
}
