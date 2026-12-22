import path from 'node:path';
import { fileURLToPath } from 'node:url';

import {
  COMPACT_DIFF_CHARS,
  DEFAULT_MODELS,
  DEFAULT_ORCAROUTER_MODELS,
  GITHUB_API_BASE,
  GLOBAL_DEADLINE_MS,
  MAX_DIFF_CHARS,
  MAX_SUGGESTION_LINES,
  OPENROUTER_API_URL,
  ORCAROUTER_API_URL,
  REPLY_MARKER,
  REQUEST_TIMEOUT_MS,
  REVIEW_MARKER,
  callLlmJson,
  createDeadline,
  defaultSleep,
  fetchAllGithubPages,
  filterFreeModels,
  githubRequest,
  hasPlaceholderCode,
  isFreeModelId,
  isNoOpSuggestion,
  normalizeSuggestedCode,
  parseModels,
  parseRetryAfterSeconds,
  redactSecrets,
  resolveProviders,
  sanitizeCodeText,
  sanitizeReviewText,
} from './review/shared.mjs';

import {
  CHUNK_TARGET_CHARS,
  MAX_CHUNKS,
  buildDiffContext,
  buildDiffPayload,
  buildUserPrompt,
  chunkReviewFiles,
  collectLocalFileContexts,
  collectOneHopContext,
  extractDependencySummary,
  fetchIncrementalFiles,
  fetchLinkedIssues,
  fetchPrDiscussions,
  fetchRemoteFileContent,
  filterIncrementalFilesToPr,
  formatReviewMarker,
  isExcludedFile,
  isSummaryComment,
  parseLastReviewedSha,
  parseValidRightLines,
} from './review/context.mjs';

import {
  PASS2_FALLBACK_NOTICE,
  PASS2_RESERVE_MS,
  buildInlineReviewComments,
  buildSystemPrompt,
  buildVerifierSystemPrompt,
  extractReviewJson,
  extractVerifierJson,
  formatInlineComment,
  formatSummaryComment,
  partitionFindings,
  reconcileReviewSummary,
  sanitizeReview,
  verifyFindingsWithPass2,
} from './review/verifier.mjs';

import {
  collectSecrets,
  createCallBudget,
  createSafeLogger,
  describeScope,
  explainFailure,
  findFilesWithoutDiff,
  findStartBlocker,
  hasDiff,
  readUnseenMarker,
  rebalanceChunks,
  reserveDeadline,
  reviewInChunks,
  skipReview,
  writeStepSummary,
} from './review/core.mjs';
import { dedupeFindings } from './review/text.mjs';
import { loadLearningMemory } from './review/memory.mjs';
import {
  extractServiceBadges,
  notifyDiscordReview,
  notifyDiscordReviewFailure,
} from './review/discord.mjs';

export {
  CHUNK_TARGET_CHARS,
  COMPACT_DIFF_CHARS,
  DEFAULT_MODELS,
  DEFAULT_ORCAROUTER_MODELS,
  GLOBAL_DEADLINE_MS,
  MAX_CHUNKS,
  MAX_DIFF_CHARS,
  MAX_SUGGESTION_LINES,
  OPENROUTER_API_URL,
  ORCAROUTER_API_URL,
  PASS2_FALLBACK_NOTICE,
  PASS2_RESERVE_MS,
  REPLY_MARKER,
  REQUEST_TIMEOUT_MS,
  REVIEW_MARKER,
  buildDiffContext,
  buildDiffPayload,
  buildInlineReviewComments,
  buildSystemPrompt,
  buildUserPrompt,
  buildVerifierSystemPrompt,
  chunkReviewFiles,
  collectLocalFileContexts,
  collectOneHopContext,
  createDeadline,
  extractDependencySummary,
  extractReviewJson,
  extractVerifierJson,
  filterFreeModels,
  formatInlineComment,
  formatReviewMarker,
  formatSummaryComment,
  hasPlaceholderCode,
  isExcludedFile,
  isFreeModelId,
  isNoOpSuggestion,
  normalizeSuggestedCode,
  parseLastReviewedSha,
  parseModels,
  parseRetryAfterSeconds,
  parseValidRightLines,
  partitionFindings,
  reconcileReviewSummary,
  resolveProviders,
  sanitizeCodeText,
  sanitizeReviewText,
  verifyFindingsWithPass2,
};

const SYSTEM_PROMPT = buildSystemPrompt();
const RISK_ORDER = { 낮음: 0, 보통: 1, 높음: 2 };
const VERDICT_ORDER = { '머지 가능': 0, '수정 후 머지 권장': 1, '필수 수정 필요': 2 };

export async function callProvidersWithFallback({
  providers = [],
  userPrompt,
  compactUserPrompt = null,
  buildCompactPrompt = null,
  fetchImpl = fetch,
  sleepImpl = defaultSleep,
  timeoutMs = REQUEST_TIMEOUT_MS,
  deadline = null,
  logger = console,
  secretsToRedact = [],
  failureEvents = null,
  budget = undefined,
}) {
  const result = await callLlmJson({
    providers,
    systemPrompt: SYSTEM_PROMPT,
    userPrompt,
    compactUserPrompt,
    buildCompactPrompt,
    parseResponse: (content, allModels) => sanitizeReview(extractReviewJson(content), allModels),
    fetchImpl,
    sleepImpl,
    timeoutMs,
    deadline,
    logger,
    secretsToRedact,
    label: 'code-review',
    failureEvents,
    budget,
  });
  return result
    ? { provider: result.provider, model: result.model, review: result.data, usedCompactDiff: result.usedCompactDiff }
    : null;
}

export async function requestReviewWithFallback({
  apiKey,
  models = DEFAULT_MODELS,
  repository,
  userPrompt,
  compactUserPrompt = null,
  buildCompactPrompt = null,
  fetchImpl = fetch,
  sleepImpl = defaultSleep,
  timeoutMs = REQUEST_TIMEOUT_MS,
  deadline = null,
  logger = console,
}) {
  const result = await callProvidersWithFallback({
    providers: [
      {
        name: 'openrouter',
        apiUrl: OPENROUTER_API_URL,
        apiKey,
        models,
        extraHeaders: { 'HTTP-Referer': `https://github.com/${repository}`, 'X-Title': 'Yorijori Code Review' },
      },
    ],
    userPrompt,
    compactUserPrompt,
    buildCompactPrompt,
    fetchImpl,
    sleepImpl,
    timeoutMs,
    deadline,
    logger,
    secretsToRedact: [apiKey],
  });
  return result ? { model: result.model, review: result.review } : null;
}

export function mergeChunkReviews(reviews) {
  if (reviews.length === 1) return reviews[0];
  const highlights = [];
  const seenHighlights = new Set();
  const walkthrough = [];
  const seenWalkthrough = new Set();
  const findings = [];

  let minScore = null;
  let maxRisk = '낮음';
  let worstVerdict = null;

  for (const rev of reviews) {
    if (typeof rev.score === 'number') {
      minScore = minScore === null ? rev.score : Math.min(minScore, rev.score);
    }
    if ((RISK_ORDER[rev.risk] ?? 1) > (RISK_ORDER[maxRisk] ?? 0)) {
      maxRisk = rev.risk;
    }
    if (rev.verdict && (worstVerdict === null || (VERDICT_ORDER[rev.verdict] ?? 0) > (VERDICT_ORDER[worstVerdict] ?? 0))) {
      worstVerdict = rev.verdict;
    }
    for (const h of rev.highlights ?? []) {
      if (!seenHighlights.has(h) && highlights.length < 2) {
        seenHighlights.add(h);
        highlights.push(h);
      }
    }
    for (const w of rev.walkthrough ?? []) {
      if (!seenWalkthrough.has(w.path)) {
        seenWalkthrough.add(w.path);
        walkthrough.push(w);
      }
    }
    findings.push(...(rev.findings ?? []));
  }

  return {
    summary: [...new Set(reviews.map((rev) => rev.summary))].join(' '),
    judgements: reviews.map(({ score, verdict }) => ({ score, verdict })),
    score: minScore,
    risk: maxRisk,
    verdict: worstVerdict,
    highlights,
    walkthrough,
    findings,
  };
}

/** 리뷰를 남기지 못한 실행을 작업 요약과 Discord에 알린다. 비밀값과 웹훅 주소는 가린다. */
async function reportReviewFailure({ env, repository, prNumber, pr = {}, reason, failures = [], filePaths, models, fetchImpl, logger }) {
  const details = failures.slice(0, 6).map((event) => `${event.provider}: ${event.reason}`);
  writeStepSummary({
    env,
    logger,
    lines: [
      '### PR 코드 리뷰 실패',
      '',
      `- PR: ${repository}#${prNumber}`,
      `- 사유: ${reason}`,
      ...details.map((detail) => `- ${detail}`),
    ],
  });
  await notifyDiscordReviewFailure({
    env,
    fetchImpl,
    logger,
    filePaths,
    prNumber,
    prTitle: pr.title,
    prUrl: pr.html_url || `https://github.com/${repository}/pull/${prNumber}`,
    reason,
    failureSummary: details.join('\n'),
    models,
    secretsToRedact: collectSecrets(env),
  });
}

async function upsertSummaryComment({
  repository,
  prNumber,
  token,
  body,
  existingIssueComments = null,
  fetchImpl = fetch,
}) {
  const commentsUrl = `${GITHUB_API_BASE}/repos/${repository}/issues/${prNumber}/comments`;
  const comments = Array.isArray(existingIssueComments)
    ? existingIssueComments
    : await fetchAllGithubPages({ baseUrl: commentsUrl, token, fetchImpl });
  const existing = comments.find(isSummaryComment);
  const url = existing?.id ? `${GITHUB_API_BASE}/repos/${repository}/issues/comments/${existing.id}` : commentsUrl;
  const method = existing?.id ? 'PATCH' : 'POST';
  const res = await githubRequest({ url, token, method, body: { body }, fetchImpl });
  if (!res.ok) throw new Error(`요약 코멘트 ${existing?.id ? '수정' : '생성'} 실패 (${res.status})`);
  const saved = await res.json();
  return { action: existing?.id ? 'updated' : 'created', commentId: saved?.id ?? existing?.id ?? null };
}

async function collectRemoteFileContexts({ files, repository, headSha, token, fetchImpl }) {
  const fullFileMap = new Map();
  const blocks = [];
  if (!headSha) return { fullFileMap, text: '' };
  let fetched = 0;
  for (const file of files) {
    if (!file || isExcludedFile(file.filename) || file.status === 'removed') continue;
    if (fetched >= 5) break;
    const content = await fetchRemoteFileContent({ repository, filePath: file.filename, ref: headSha, token, fetchImpl });
    if (!content) continue;
    fullFileMap.set(file.filename, content);
    blocks.push(`### Context File: ${file.filename}\n${content}`);
    fetched += 1;
  }
  return { fullFileMap, text: blocks.join('\n\n') };
}

export async function runCodeReview({
  env = process.env,
  fetchImpl = fetch,
  sleepImpl = defaultSleep,
  logger: rawLogger = console,
  timeoutMs = REQUEST_TIMEOUT_MS,
  deadlineMs = GLOBAL_DEADLINE_MS,
  nowFn = Date.now,
  repoRoot = process.cwd(),
  forceFullDiff = false,
  useLocalCheckout = true,
} = {}) {
  const allSecrets = collectSecrets(env);
  const logger = createSafeLogger(rawLogger, allSecrets);
  const githubToken = String(env.GITHUB_TOKEN ?? '').trim();
  const repository = String(env.GITHUB_REPOSITORY ?? '').trim();
  const prNumber = Number.parseInt(String(env.PR_NUMBER ?? '').trim(), 10);

  const { providers, orcaRouterKey, openRouterKey } = resolveProviders({ env, repository, logger });
  if (!orcaRouterKey && !openRouterKey) {
    logger.log('[code-review] ORCAROUTER_API_KEY와 OPENROUTER_API_KEY가 모두 설정되지 않아 코드 리뷰를 건너뜁니다.');
    return { status: 'skipped', reason: 'missing_api_keys' };
  }
  if (providers.length === 0) {
    logger.log('[code-review] 활성화된 무료 리뷰 프로바이더가 없어 코드 리뷰를 건너뜁니다.');
    return { status: 'skipped', reason: 'fallback_disabled' };
  }

  if (!githubToken || !repository || !Number.isInteger(prNumber) || prNumber <= 0) {
    logger.warn('[code-review] GitHub PR 컨텍스트가 불완전하여 코드 리뷰를 건너뜁니다.');
    return { status: 'skipped', reason: 'missing_github_context' };
  }

  const deadline = createDeadline(deadlineMs, nowFn);
  const allModels = [...DEFAULT_ORCAROUTER_MODELS, ...DEFAULT_MODELS, ...providers.flatMap((p) => p.models)];
  const prUrl = `${GITHUB_API_BASE}/repos/${repository}/pulls/${prNumber}`;

  const prRes = await githubRequest({ url: prUrl, token: githubToken, fetchImpl });
  if (!prRes.ok) throw new Error(`PR 정보 조회 실패 (${prRes.status})`);
  const pr = await prRes.json();
  const headSha = pr?.head?.sha ?? '';
  const blocker = findStartBlocker({ pr, repository, checkoutSha: useLocalCheckout ? env.CHECKOUT_SHA : '' });
  if (blocker) return skipReview({ env, logger, reason: blocker });

  // Fetch existing PR comments once for incremental SHA detection, discussion context, and summary upsert
  let existingIssueComments = [];
  try {
    existingIssueComments = await fetchAllGithubPages({
      baseUrl: `${GITHUB_API_BASE}/repos/${repository}/issues/${prNumber}/comments`,
      token: githubToken,
      fetchImpl,
    });
  } catch (error) {
    logger.warn(`[code-review] 기존 PR 이슈 코멘트 조회 생략: ${error?.message ?? error}`);
  }

  let existingReviewComments = [];
  try {
    existingReviewComments = await fetchAllGithubPages({
      baseUrl: `${prUrl}/comments`,
      token: githubToken,
      fetchImpl,
    });
  } catch (error) {
    logger.warn(`[code-review] 기존 인라인 코멘트 조회 생략: ${error?.message ?? error}`);
  }

  const existingSummary = existingIssueComments.find(isSummaryComment);
  const lastReviewedSha = parseLastReviewedSha(existingSummary?.body);

  // Always fetch authoritative PR /files so validLinesByPath & rightLinesByPath never cause 422
  const prFiles = await fetchAllGithubPages({ baseUrl: `${prUrl}/files`, token: githubToken, fetchImpl });
  const prDiffMeta = buildDiffContext(prFiles);
  const { validLinesByPath, rightLinesByPath } = prDiffMeta;

  let files = prFiles;
  let incremental = false;
  if (!forceFullDiff && lastReviewedSha && headSha && lastReviewedSha !== headSha) {
    const incFiles = await fetchIncrementalFiles({
      repository,
      baseSha: lastReviewedSha,
      headSha,
      token: githubToken,
      fetchImpl,
      logger,
    });
    if (incFiles) {
      files = filterIncrementalFilesToPr(incFiles, prFiles, validLinesByPath);
      incremental = true;
      logger.log(`[code-review] 증분 리뷰 모드 적용 (${lastReviewedSha.slice(0, 7)}...${headSha.slice(0, 7)}, 교집합 파일 ${files.length}개)`);
    }
  }

  files = files.filter((file) => hasDiff(file) && !isExcludedFile(file.filename));
  const targetPaths = files.map((file) => file.filename);
  // 이번에 다시 보지 않는 파일 가운데 앞에서 못 본 것은 계속 못 본 파일로 남긴다.
  const prPaths = new Set(prFiles.map((file) => file.filename));
  const alreadyUnseen = [
    ...findFilesWithoutDiff(prFiles, isExcludedFile),
    ...readUnseenMarker(existingSummary?.body).filter((p) => prPaths.has(p) && !targetPaths.includes(p)),
  ];

  if (files.length === 0) {
    const body = formatSummaryComment({
      review: {
        summary: incremental
          ? '이전 리뷰 이후 새로 검토할 코드 변경 사항이 없습니다.'
          : '검토 대상 코드 변경 사항이 없습니다.',
        risk: alreadyUnseen.length > 0 ? '보통' : '낮음',
        walkthrough: [],
        findings: [],
      },
      omittedPaths: alreadyUnseen,
      incomplete: alreadyUnseen.length > 0,
      reviewableCount: 0,
      headSha,
      models: allModels,
    });
    await upsertSummaryComment({ repository, prNumber, token: githubToken, body, existingIssueComments, fetchImpl });
    logger.log('[code-review] 검토 대상 파일이 없어 요약 코멘트만 갱신했습니다.');
    return { status: 'completed', inlinePostedCount: 0, generalCount: 0, incremental };
  }

  // Gather rich low-cost ($0) context in parallel where possible
  const [linkedIssues, discussions, memory] = await Promise.all([
    fetchLinkedIssues({ repository, prBody: pr.body, token: githubToken, fetchImpl, logger }),
    fetchPrDiscussions({
      repository,
      prNumber,
      token: githubToken,
      fetchImpl,
      existingReviewComments,
      existingIssueComments,
      logger,
    }),
    loadLearningMemory({ repository, token: githubToken, fetchImpl, repoRoot, logger }),
  ]);

  const dependencySummary = extractDependencySummary({ files, repoRoot });
  const oneHop = useLocalCheckout ? collectOneHopContext({ files, repoRoot }) : { references: [], text: '' };
  const moduleChunks = chunkReviewFiles(files, CHUNK_TARGET_CHARS, MAX_CHUNKS);
  const chunks = rebalanceChunks(moduleChunks);
  const mergedFullFileMap = new Map();
  const failureEvents = [];
  // v3가 길이 초과 뒤 줄여 보낼 수 있던 묶음만 센다. 줄여도 같은 요청이면 v3도 다시 보내지 않았다.
  const compactable = moduleChunks.filter(
    (group) =>
      linkedIssues.text ||
      oneHop.text ||
      (useLocalCheckout && collectLocalFileContexts({ files: group, repoRoot }).text) ||
      buildDiffContext(group, COMPACT_DIFF_CHARS).truncated,
  );
  const modelCount = providers.flatMap((provider) => provider.models).length;
  const budget = createCallBudget({ compactRetries: compactable.length * modelCount });
  const chunkDeadline = reserveDeadline(deadline);

  const callChunk = async (chunkFiles, { total, timeoutMs: chunkTimeoutMs, allowCompact = false, useCompact = false }) => {
    const localCtx = useLocalCheckout
      ? collectLocalFileContexts({ files: chunkFiles, repoRoot })
      : await collectRemoteFileContexts({ files: chunkFiles, repository, headSha, token: githubToken, fetchImpl });
    for (const [filePath, content] of localCtx.fullFileMap) mergedFullFileMap.set(filePath, content);

    const promptBase = {
      title: pr.title,
      body: pr.body,
      dependencySummary,
      discussionsText: discussions.text,
      memoryContext: memory.text,
      scopeNote: describeScope(chunkFiles.length, total),
    };
    const fullDiff = buildDiffContext(chunkFiles, MAX_DIFF_CHARS);
    const compactDiff = buildDiffContext(chunkFiles, COMPACT_DIFF_CHARS);
    const compactPrompt = buildUserPrompt({ ...promptBase, diffText: compactDiff.diffText });
    const fullPrompt = buildUserPrompt({
      ...promptBase,
      diffText: fullDiff.diffText,
      linkedIssuesText: linkedIssues.text,
      localFilesText: localCtx.text,
      oneHopText: oneHop.text,
    });

    const chunkFailures = [];
    const result = await callProvidersWithFallback({
      providers,
      userPrompt: useCompact ? compactPrompt : fullPrompt,
      compactUserPrompt: allowCompact ? compactPrompt : null,
      fetchImpl,
      sleepImpl,
      timeoutMs: chunkTimeoutMs,
      deadline: chunkDeadline,
      logger,
      secretsToRedact: allSecrets,
      failureEvents: chunkFailures,
      budget,
    });
    failureEvents.push(...chunkFailures);
    return {
      review: result?.review,
      failure: chunkFailures.at(-1)?.kind,
      omittedPaths: (useCompact || result?.usedCompactDiff ? compactDiff : fullDiff).omittedPaths,
    };
  };

  const { reviews, failedPaths, omittedPaths } = await reviewInChunks({
    chunks,
    callChunk,
    budget,
    requestTimeoutMs: timeoutMs,
  });

  if (reviews.length === 0) {
    const reason = explainFailure(failureEvents, chunkDeadline);
    await reportReviewFailure({
      env,
      repository,
      prNumber,
      pr,
      reason,
      failures: failureEvents,
      filePaths: targetPaths,
      models: allModels,
      fetchImpl,
      logger,
    });
    return { status: 'skipped', reason, llmCalls: budget.used };
  }

  const mergedReview = mergeChunkReviews(reviews);
  mergedReview.findings = dedupeFindings(mergedReview.findings);

  // Conditional Pass 2 skeptical verifier (0 LLM calls if Pass 1 has 0 Critical/Major candidates)
  const verification = await verifyFindingsWithPass2({
    review: mergedReview,
    fullFileMap: mergedFullFileMap,
    oneHopText: oneHop.text,
    discussionsText: discussions.text,
    memoryContext: memory.text,
    dependencySummary,
    prTitle: pr.title,
    prBody: pr.body,
    providers,
    fetchImpl,
    sleepImpl,
    timeoutMs,
    deadline,
    logger,
    secretsToRedact: allSecrets,
    budget,
  });
  const verificationFailed = Boolean(verification.pass2FallbackNotice);
  const unseenPaths = [...omittedPaths, ...alreadyUnseen];
  const incomplete = failedPaths.length > 0 || unseenPaths.length > 0 || verificationFailed;
  const reviewedFileCount = targetPaths.filter((p) => !failedPaths.includes(p) && !omittedPaths.includes(p)).length;

  const finalReview = reconcileReviewSummary(mergedReview, verification.verifiedFindings, {
    incomplete,
    reviewedFileCount,
    unseenFileCount: new Set([...failedPaths, ...unseenPaths]).size,
  });

  // 검토하는 동안 새 커밋이 왔거나 다른 실행이 댓글을 남겼을 수 있어, 올리기 직전에 다시 읽는다.
  try {
    const latestPr = await githubRequest({ url: prUrl, token: githubToken, fetchImpl });
    const latestSha = latestPr.ok ? (await latestPr.json())?.head?.sha : headSha;
    if (latestSha && latestSha !== headSha) return skipReview({ env, logger, budget, reason: 'superseded' });
    [existingIssueComments, existingReviewComments] = await Promise.all(
      [`${GITHUB_API_BASE}/repos/${repository}/issues/${prNumber}/comments`, `${prUrl}/comments`].map((baseUrl) =>
        fetchAllGithubPages({ baseUrl, token: githubToken, fetchImpl }),
      ),
    );
  } catch (error) {
    logger.warn(`[code-review] 게시 전 상태 재확인 생략: ${error?.message ?? error}`);
  }

  const latestReviewedSha = parseLastReviewedSha(existingIssueComments.find(isSummaryComment)?.body);
  if (latestReviewedSha === headSha && (failedPaths.length > 0 || verificationFailed || incremental)) {
    return skipReview({ env, logger, budget, reason: 'already_reviewed' });
  }

  const { inlineToPost, generalFindings, skippedDuplicates } = partitionFindings({
    findings: finalReview.findings,
    validLinesByPath,
    existingComments: existingReviewComments,
  });

  let inlinePostedCount = 0;
  const finalGeneralFindings = [...generalFindings];
  if (inlineToPost.length > 0) {
    const comments = buildInlineReviewComments({
      findings: inlineToPost,
      validLinesByPath,
      rightLinesByPath,
      models: allModels,
    });
    const reviewRes = await githubRequest({
      url: `${prUrl}/reviews`,
      token: githubToken,
      method: 'POST',
      body: {
        commit_id: headSha,
        event: 'COMMENT',
        comments,
      },
      fetchImpl,
    });
    if (reviewRes.ok) {
      inlinePostedCount = inlineToPost.length;
    } else {
      logger.warn(`[code-review] 인라인 리뷰 등록 실패 (HTTP ${reviewRes.status}), 일반 검토 사항으로 이관합니다.`);
      finalGeneralFindings.push(...inlineToPost);
    }
  }

  const summaryBody = formatSummaryComment({
    review: finalReview,
    inlinePostedCount,
    skippedDuplicates,
    generalFindings: finalGeneralFindings,
    notes: verification.notes,
    pass2FallbackNotice: verification.pass2FallbackNotice,
    failedPaths,
    omittedPaths: unseenPaths,
    incomplete,
    reviewableCount: reviewedFileCount,
    headSha: failedPaths.length > 0 ? (latestReviewedSha ?? '') : headSha,
    models: allModels,
  });
  await upsertSummaryComment({
    repository,
    prNumber,
    token: githubToken,
    body: summaryBody,
    existingIssueComments,
    fetchImpl,
  });

  await notifyDiscordReview({
    env,
    fetchImpl,
    logger,
    filePaths: targetPaths,
    serviceBadges: extractServiceBadges(targetPaths),
    prNumber,
    prTitle: pr.title,
    prUrl: pr.html_url || `https://github.com/${repository}/pull/${prNumber}`,
    author: pr.user?.login ?? '',
    score: finalReview.score,
    risk: finalReview.risk,
    verdict: finalReview.verdict,
    reviewedFileCount,
    findings: finalReview.findings,
    summary: finalReview.summary,
  }).catch((error) => {
    const safeMsg = redactSecrets(error?.message ?? error, allSecrets);
    logger.warn(`[code-review] Discord 알림 전송 생략: ${safeMsg}`);
  });

  logger.log(
    `[code-review] 리뷰 게시 완료 (inline: ${inlinePostedCount}, general: ${finalGeneralFindings.length}, notes: ${verification.notes.length}, pass2: ${verification.pass2Status}, LLM 호출: ${budget.used}회)`,
  );
  return {
    status: 'completed',
    inlinePostedCount,
    generalCount: finalGeneralFindings.length,
    notesCount: verification.notes.length,
    pass2Called: verification.pass2Called,
    pass2Status: verification.pass2Status,
    incremental,
    chunksCount: chunks.length,
    llmCalls: budget.used,
  };
}

const isDirectRun =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));

if (isDirectRun) {
  try {
    await runCodeReview();
  } catch (error) {
    const safeMsg = redactSecrets(error?.message ?? error, collectSecrets(process.env));
    console.error(`[code-review] 치명적 오류: ${safeMsg}`);
    process.exitCode = 1;
    await reportReviewFailure({
      env: process.env,
      repository: process.env.GITHUB_REPOSITORY,
      prNumber: process.env.PR_NUMBER,
      reason: 'unexpected_error',
      failures: [{ provider: 'github', reason: safeMsg }],
      models: DEFAULT_ORCAROUTER_MODELS,
      fetchImpl: fetch,
      logger: console,
    });
  }
}
