import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { GITHUB_API_BASE, githubRequest, redactSecrets } from './review/shared.mjs';
import {
  DISCORD_COLORS,
  classifyBackendDomains,
  classifyPathDomain,
  extractServiceBadges,
  resolveDomainWebhooks,
  sendDiscordEmbed,
  truncateText,
} from './review/discord.mjs';

const ALLOWED_PR_ACTIONS = new Set(['opened', 'reopened', 'ready_for_review', 'closed']);
const ALLOWED_PUSH_REFS = new Set(['refs/heads/develop', 'refs/heads/main']);
const PR_ACTION_LABELS = { opened: '오픈', reopened: '재오픈', ready_for_review: '리뷰 준비 완료' };

const WORKFLOW_FAILURE_ROUTES = {
  'ai-ci': { badge: '[AI]', envKey: 'DISCORD_WEBHOOK_CI_ALERT', channel: 'ci_alert', username: '요리조리 CI 장애알림', color: DISCORD_COLORS.RED },
  'infra-validate': { badge: '[Infra]', envKey: 'DISCORD_WEBHOOK_CI_ALERT', channel: 'ci_alert', username: '요리조리 CI 장애알림', color: DISCORD_COLORS.RED },
  deploy: { badge: '[Infra]', envKey: 'DISCORD_WEBHOOK_CI_ALERT', channel: 'ci_alert', username: '요리조리 CI 장애알림', color: DISCORD_COLORS.RED },
  'backend-ci': { badge: '[BE]', envKey: 'DISCORD_WEBHOOK_CI_ALERT', channel: 'ci_alert', username: '요리조리 CI 장애알림', color: DISCORD_COLORS.RED },
};

async function fetchPrChangedFilePaths({ repository, prNumber, token, fetchImpl, logger }) {
  if (!repository || !prNumber || !token) return [];
  try {
    const url = `${GITHUB_API_BASE}/repos/${repository}/pulls/${prNumber}/files?per_page=100`;
    const res = await githubRequest({ url, token, fetchImpl, timeoutMs: 10_000 });
    if (!res.ok) {
      logger.warn(`[discord-notify] PR 파일 목록 조회 실패 (HTTP ${res.status}), 기본 배지로 진행합니다.`);
      return [];
    }
    const items = await res.json();
    return Array.isArray(items) ? items.map((item) => item?.filename).filter(Boolean) : [];
  } catch (error) {
    logger.warn(`[discord-notify] PR 파일 목록 조회 오류: ${redactSecrets(error?.message ?? error, [token])}`);
    return [];
  }
}

function formatRequestedReviewers(pr) {
  const users = (pr?.requested_reviewers ?? []).map((u) => (u?.login ? `@${u.login}` : '')).filter(Boolean);
  const teams = (pr?.requested_teams ?? []).map((t) => t?.name || '').filter(Boolean);
  return [...users, ...teams].join(', ') || '지정 없음';
}

async function dispatchEmbed({ webhookUrl, username, embed, channel, extra = {}, fetchImpl, logger }) {
  const result = await sendDiscordEmbed({
    webhookUrl,
    username,
    embeds: [{ ...embed, timestamp: new Date().toISOString() }],
    fetchImpl,
    logger,
  });
  return { status: result.sent ? 'sent' : 'failed', channel, ...extra, result };
}

function domainBadgeFor(filePaths, domain) {
  const domainPaths = filePaths.filter((p) => classifyPathDomain(p) === domain);
  return extractServiceBadges(domainPaths, domain);
}

async function handlePullRequest({ payload, env, fetchImpl, logger }) {
  const action = String(payload?.action ?? '');
  const pr = payload?.pull_request;
  if (!pr || !ALLOWED_PR_ACTIONS.has(action)) return { status: 'skipped', reason: 'unsupported_action' };
  if (action === 'closed' && pr.merged !== true) return { status: 'skipped', reason: 'closed_without_merge' };
  if (action !== 'closed' && pr.draft === true) return { status: 'skipped', reason: 'draft_pr' };

  const repository = String(env.GITHUB_REPOSITORY ?? payload?.repository?.full_name ?? '').trim();
  const filePaths = await fetchPrChangedFilePaths({
    repository,
    prNumber: pr.number,
    token: String(env.GITHUB_TOKEN ?? '').trim(),
    fetchImpl,
    logger,
  });
  const domains = classifyBackendDomains(filePaths);
  const overallBadge = extractServiceBadges(filePaths);
  const isMerged = action === 'closed' && pr.merged === true;
  const actionLabel = isMerged ? '머지 완료' : PR_ACTION_LABELS[action] || '오픈';
  const color = isMerged ? DISCORD_COLORS.PURPLE : DISCORD_COLORS.BLUE;
  const changedFiles = Number.isFinite(pr.changed_files) ? pr.changed_files : filePaths.length;

  const buildPrEmbed = (badge) => ({
    title: `${badge} PR #${pr.number} ${actionLabel}`,
    url: pr.html_url || '',
    description: truncateText(String(pr.title ?? '(제목 없음)'), 300),
    color,
    fields: [
      { name: '서비스', value: badge, inline: true },
      { name: '작성자', value: pr.user?.login ? `@${pr.user.login}` : '알 수 없음', inline: true },
      { name: '브랜치', value: `\`${pr.base?.ref || '?'} <- ${pr.head?.ref || '?'}\``, inline: true },
      { name: '변경 규모', value: `+${pr.additions ?? 0} / -${pr.deletions ?? 0} (${changedFiles} files)`, inline: true },
      { name: '요청 리뷰어', value: formatRequestedReviewers(pr), inline: false },
    ],
  });

  const results = {};
  const channels = [];
  const sentUrls = new Set();

  for (const target of resolveDomainWebhooks(domains, env)) {
    const badge = domainBadgeFor(filePaths, target.domain);
    const res = await dispatchEmbed({
      webhookUrl: target.webhookUrl,
      username: '요리조리 PR 알림',
      channel: target.channel,
      extra: { badge },
      fetchImpl,
      logger,
      embed: buildPrEmbed(badge),
    });
    sentUrls.add(target.webhookUrl);
    results[target.domain] = res;
    if (res.status === 'sent') channels.push(target.channel);
  }

  const flowUrl = String(env.DISCORD_WEBHOOK_PR_REVIEW ?? '').trim();
  if (flowUrl && !sentUrls.has(flowUrl)) {
    const flowRes = await dispatchEmbed({
      webhookUrl: flowUrl,
      username: '요리조리 PR 알림',
      channel: 'pr_review',
      extra: { badge: overallBadge },
      fetchImpl,
      logger,
      embed: buildPrEmbed(overallBadge),
    });
    results.pr_review = flowRes;
    if (flowRes.status === 'sent') channels.push('pr_review');
  }

  const anySent = channels.length > 0;
  return { status: anySent ? 'sent' : 'failed', channels, domains, badge: overallBadge, results };
}

async function handlePullRequestReview({ payload, env, fetchImpl, logger }) {
  const review = payload?.review;
  const pr = payload?.pull_request;
  if (payload?.action !== 'submitted' || !review || !pr) return { status: 'skipped', reason: 'unsupported_action' };
  if (review.user?.type === 'Bot' || String(review.user?.login ?? '').endsWith('[bot]')) {
    return { status: 'skipped', reason: 'bot_review_ignored' };
  }

  const state = String(review.state ?? '').toLowerCase();
  if (state !== 'approved' && state !== 'changes_requested') {
    return { status: 'skipped', reason: 'ignored_review_state' };
  }

  const repository = String(env.GITHUB_REPOSITORY ?? payload?.repository?.full_name ?? '').trim();
  const filePaths = await fetchPrChangedFilePaths({
    repository,
    prNumber: pr.number,
    token: String(env.GITHUB_TOKEN ?? '').trim(),
    fetchImpl,
    logger,
  });
  const domains = classifyBackendDomains(filePaths);
  const overallBadge = extractServiceBadges(filePaths);
  const isApproved = state === 'approved';
  const description = [pr.title ? `**${pr.title}**` : '', truncateText(String(review.body ?? '').trim(), 240)]
    .filter(Boolean)
    .join('\n');

  const targets = resolveDomainWebhooks(domains, env);
  const results = {};
  const channels = [];

  for (const target of targets) {
    const badge = domainBadgeFor(filePaths, target.domain);
    const res = await dispatchEmbed({
      webhookUrl: target.webhookUrl,
      username: '요리조리 PR 리뷰',
      channel: target.channel,
      extra: { state, badge },
      fetchImpl,
      logger,
      embed: {
        title: `${badge} PR #${pr.number} ${isApproved ? '리뷰 승인' : '수정 요청'}`,
        url: review.html_url || pr.html_url || '',
        description: truncateText(description, 500),
        color: isApproved ? DISCORD_COLORS.GREEN : DISCORD_COLORS.ORANGE,
        fields: [
          { name: '판정', value: isApproved ? '승인 (Approved)' : '수정 요청 (Changes Requested)', inline: true },
          { name: '리뷰어', value: review.user?.login ? `@${review.user.login}` : '알 수 없음', inline: true },
          { name: '작성자', value: pr.user?.login ? `@${pr.user.login}` : '알 수 없음', inline: true },
        ],
      },
    });
    results[target.domain] = res;
    if (res.status === 'sent') channels.push(target.channel);
  }

  return { status: channels.length > 0 ? 'sent' : 'failed', channels, domains, state, badge: overallBadge, results };
}

async function handlePush({ payload, env, fetchImpl, logger }) {
  const ref = String(payload?.ref ?? '').trim();
  if (!ALLOWED_PUSH_REFS.has(ref)) return { status: 'skipped', reason: 'ignored_branch' };
  if (payload?.deleted === true) return { status: 'skipped', reason: 'branch_deleted' };

  const commits = Array.isArray(payload?.commits) ? payload.commits : [];
  const sourceCommits = commits.length > 0 ? commits : payload?.head_commit ? [payload.head_commit] : [];
  const filePaths = sourceCommits.flatMap((c) => [...(c?.added ?? []), ...(c?.modified ?? []), ...(c?.removed ?? [])]);
  const domains = classifyBackendDomains(filePaths);
  const overallBadge = extractServiceBadges(filePaths);
  const branch = ref.replace('refs/heads/', '');
  const pusher = payload?.pusher?.name || payload?.sender?.login || '알 수 없음';
  const compareUrl = payload?.compare || payload?.head_commit?.url || '';

  const commitLines = commits.slice(0, 5).map((c) => {
    const sha = String(c?.id ?? '').slice(0, 7) || 'commit';
    const msg = truncateText(String(c?.message ?? '').split('\n')[0].trim() || '(메시지 없음)', 80);
    return c?.url ? `- [\`${sha}\`](${c.url}) ${msg}` : `- \`${sha}\` ${msg}`;
  });
  if (commits.length > 5) commitLines.push(`외 ${commits.length - 5}건`);

  const results = {};
  const channels = [];
  for (const target of resolveDomainWebhooks(domains, env)) {
    const domainBadge = domainBadgeFor(filePaths, target.domain);
    const fields = [
      { name: '서비스', value: domainBadge, inline: true },
      { name: '브랜치', value: `\`${branch}\``, inline: true },
      { name: '푸셔', value: `@${pusher}`, inline: true },
      { name: '커밋 수', value: `${commits.length}건`, inline: true },
      ...(commitLines.length > 0 ? [{ name: '주요 커밋', value: truncateText(commitLines.join('\n'), 1024), inline: false }] : []),
      ...(compareUrl ? [{ name: 'Compare', value: `[변경 내역 보기](${compareUrl})`, inline: false }] : []),
    ];

    const res = await dispatchEmbed({
      webhookUrl: target.webhookUrl,
      username: target.username,
      channel: target.channel,
      extra: { badge: domainBadge },
      fetchImpl,
      logger,
      embed: {
        title: `${domainBadge} ${branch} 브랜치 푸시 (${commits.length}건)`,
        url: compareUrl,
        color: branch === 'main' ? DISCORD_COLORS.GREEN : DISCORD_COLORS.BLUE,
        fields,
      },
    });
    results[target.domain] = res;
    if (res.status === 'sent') channels.push(target.channel);
  }

  return { status: channels.length > 0 ? 'sent' : 'failed', channels, domains, badge: overallBadge, results };
}

async function handleWorkflowRun({ payload, env, fetchImpl, logger }) {
  const wf = payload?.workflow_run;
  if (payload?.action !== 'completed' || !wf) return { status: 'skipped', reason: 'not_completed' };

  const wfName = String(wf.name ?? '').trim();
  const wfPath = String(wf.path ?? '').trim();
  if (wfName === 'discord-notify' || wfPath.endsWith('/discord-notify.yml') || wfPath === 'discord-notify.yml') {
    return { status: 'skipped', reason: 'self_workflow_ignored' };
  }
  if (wf.conclusion !== 'failure') return { status: 'skipped', reason: 'not_failure' };

  const actor = wf.triggering_actor?.login || wf.actor?.login || payload?.sender?.login || '알 수 없음';
  const headline = wf.display_title || String(wf.head_commit?.message ?? '').split('\n')[0] || '워크플로 실행이 실패했습니다.';

  if (wfName === 'pr-rules') {
    const prNumber = wf.pull_requests?.[0]?.number;
    const repository = String(env.GITHUB_REPOSITORY ?? payload?.repository?.full_name ?? '').trim();
    const filePaths = prNumber
      ? await fetchPrChangedFilePaths({
          repository,
          prNumber,
          token: String(env.GITHUB_TOKEN ?? '').trim(),
          fetchImpl,
          logger,
        })
      : [];
    const domains = classifyBackendDomains(filePaths);
    const results = {};
    const channels = [];

    for (const target of resolveDomainWebhooks(domains, env)) {
      const badge = domainBadgeFor(filePaths, target.domain);
      const res = await dispatchEmbed({
        webhookUrl: target.webhookUrl,
        username: '요리조리 PR 규칙 알림',
        channel: target.channel,
        extra: { badge },
        fetchImpl,
        logger,
        embed: {
          title: `${badge} pr-rules 규칙 검사 안내`,
          url: wf.html_url || '',
          description: truncateText(headline, 300),
          color: DISCORD_COLORS.ORANGE,
          fields: [
            { name: '워크플로', value: 'pr-rules', inline: true },
            { name: '브랜치', value: `\`${wf.head_branch || '알 수 없음'}\``, inline: true },
            { name: '실행자', value: `@${actor}`, inline: true },
            ...(wf.html_url ? [{ name: '실패 로그', value: `[워크플로 로그 확인](${wf.html_url})`, inline: false }] : []),
          ],
        },
      });
      results[target.domain] = res;
      if (res.status === 'sent') channels.push(target.channel);
    }

    return { status: channels.length > 0 ? 'sent' : 'failed', channels, domains, results };
  }

  const route = WORKFLOW_FAILURE_ROUTES[wfName] ?? WORKFLOW_FAILURE_ROUTES['backend-ci'];
  return dispatchEmbed({
    webhookUrl: env[route.envKey],
    username: route.username,
    channel: route.channel,
    extra: { badge: route.badge },
    fetchImpl,
    logger,
    embed: {
      title: `${route.badge} ${wfName || '워크플로'} 실행 실패`,
      url: wf.html_url || '',
      description: truncateText(headline, 300),
      color: route.color,
      fields: [
        { name: '워크플로', value: wfName || '알 수 없음', inline: true },
        { name: '브랜치', value: `\`${wf.head_branch || '알 수 없음'}\``, inline: true },
        { name: '실행자', value: `@${actor}`, inline: true },
        ...(wf.html_url ? [{ name: '실패 로그', value: `[워크플로 로그 확인](${wf.html_url})`, inline: false }] : []),
      ],
    },
  });
}

export async function handleDiscordEvent({
  eventName,
  payload,
  env = process.env,
  fetchImpl = fetch,
  logger = console,
} = {}) {
  const handlers = {
    pull_request: handlePullRequest,
    pull_request_review: handlePullRequestReview,
    push: handlePush,
    workflow_run: handleWorkflowRun,
  };
  const handler = handlers[String(eventName ?? '').trim()];
  return handler ? handler({ payload, env, fetchImpl, logger }) : { status: 'skipped', reason: 'unsupported_event' };
}

export async function runDiscordNotifyFromEnv({ env = process.env, fetchImpl = fetch, logger = console } = {}) {
  const eventName = String(env.GITHUB_EVENT_NAME ?? '').trim();
  const eventPath = String(env.GITHUB_EVENT_PATH ?? '').trim();
  if (!eventName || !eventPath) {
    logger.warn('[discord-notify] GITHUB_EVENT_NAME 또는 GITHUB_EVENT_PATH가 없어 종료합니다.');
    return { status: 'skipped', reason: 'missing_event_context' };
  }
  try {
    const payload = JSON.parse(fs.readFileSync(eventPath, 'utf8'));
    return handleDiscordEvent({ eventName, payload, env, fetchImpl, logger });
  } catch (error) {
    logger.warn(`[discord-notify] 이벤트 페이로드 파싱 실패: ${error?.message ?? error}`);
    return { status: 'skipped', reason: 'invalid_event_payload' };
  }
}

const isDirectRun =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));

if (isDirectRun) {
  try {
    await runDiscordNotifyFromEnv();
  } catch (error) {
    const safeMsg = redactSecrets(error?.message ?? error, [
      process.env.DISCORD_WEBHOOK_PR_REVIEW,
      process.env.DISCORD_WEBHOOK_CI_ALERT,
      process.env.DISCORD_WEBHOOK_BE_FEED,
      process.env.DISCORD_WEBHOOK_AI_FEED,
      process.env.DISCORD_WEBHOOK_INFRA_FEED,
      process.env.GITHUB_TOKEN,
    ]);
    console.warn(`[discord-notify] 알림 처리 중 예외 발생 (무시): ${safeMsg}`);
  }
}
