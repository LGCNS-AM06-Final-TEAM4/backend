import { normalizeRepoPath, redactSecrets, sanitizeReviewText } from './shared.mjs';

export const AI_SERVICE_MODULES = new Set(['combination-service']);
export const INFRA_SERVICE_MODULES = new Set([
  'infra', 'docker', 'gateway', 'eureka-server', 'config-server', '.github',
]);
export const BE_SERVICE_MODULES = new Set([
  'catalog-service', 'community-service', 'identity-service',
  'order-service', 'preference-service', 'common', 'docs',
]);
export const BACKEND_SERVICE_MODULES = new Set([
  ...AI_SERVICE_MODULES,
  ...INFRA_SERVICE_MODULES,
  ...BE_SERVICE_MODULES,
]);

export const DISCORD_COLORS = {
  RED: 0xed4245, YELLOW: 0xfee75c, GREEN: 0x57f287,
  BLUE: 0x5865f2, PURPLE: 0x9b59b6, ORANGE: 0xe67e22,
};

const DOMAIN_LABELS = { be: 'BE', ai: 'AI', infra: 'Infra' };
const DOMAIN_ORDER = ['be', 'ai', 'infra'];
const MAX_BADGE_SERVICES = 3;

export function truncateText(text, maxLen) {
  const str = String(text ?? '');
  if (!Number.isInteger(maxLen) || maxLen <= 0) return '';
  if (str.length <= maxLen) return str;
  return maxLen <= 3 ? str.slice(0, maxLen) : `${str.slice(0, maxLen - 3)}...`;
}

function getTopSegment(rawPath) {
  const normalized = normalizeRepoPath(rawPath).replace(/^\/+/, '');
  return normalized ? normalized.split('/')[0] : '';
}

export function classifyPathDomain(rawPath) {
  const top = getTopSegment(rawPath);
  if (!top) return null;
  if (AI_SERVICE_MODULES.has(top)) return 'ai';
  if (INFRA_SERVICE_MODULES.has(top)) return 'infra';
  return 'be';
}

export function classifyBackendDomains(filePaths = []) {
  if (!Array.isArray(filePaths) || filePaths.length === 0) return ['be'];
  const domains = new Set();
  for (const rawPath of filePaths) {
    const domain = classifyPathDomain(rawPath);
    if (domain) domains.add(domain);
  }
  const ordered = DOMAIN_ORDER.filter((d) => domains.has(d));
  return ordered.length > 0 ? ordered : ['be'];
}

function formatDomainPrefix(domains) {
  const labels = (Array.isArray(domains) ? domains : [domains])
    .map((d) => DOMAIN_LABELS[d])
    .filter(Boolean);
  return labels.length > 0 ? labels.join('/') : 'BE';
}

function formatServiceBadgeList(services, domains = null) {
  const unique = [...new Set(services.filter((s) => typeof s === 'string' && s.trim()))].sort();
  const prefix = formatDomainPrefix(domains ?? (unique.length > 0 ? classifyBackendDomains(unique) : ['be']));
  if (unique.length === 0) return `[${prefix}]`;
  if (unique.length <= MAX_BADGE_SERVICES) return `[${prefix} ${unique.join(', ')}]`;
  return `[${prefix} ${unique.slice(0, MAX_BADGE_SERVICES).join(', ')} 외 ${unique.length - MAX_BADGE_SERVICES}개]`;
}

export function extractServiceBadges(filePaths = [], forcedDomain = null) {
  if (!Array.isArray(filePaths) || filePaths.length === 0) {
    return `[${formatDomainPrefix(forcedDomain ?? ['be'])}]`;
  }
  const matched = [];
  for (const rawPath of filePaths) {
    const top = getTopSegment(rawPath);
    if (BACKEND_SERVICE_MODULES.has(top)) matched.push(top);
  }
  const domains = forcedDomain ? [forcedDomain] : classifyBackendDomains(filePaths);
  return formatServiceBadgeList(matched, domains);
}

function resolveServiceBadge(serviceBadges) {
  if (typeof serviceBadges === 'string') {
    const trimmed = serviceBadges.trim();
    return !trimmed ? '[BE]' : trimmed.startsWith('[') ? trimmed : `[BE ${trimmed}]`;
  }
  return Array.isArray(serviceBadges) ? formatServiceBadgeList(serviceBadges) : '[BE]';
}

export function isValidDiscordWebhookUrl(url) {
  if (typeof url !== 'string' || !url.trim()) return false;
  try {
    const parsed = new URL(url.trim());
    if (parsed.protocol !== 'https:' || (parsed.hostname !== 'discord.com' && parsed.hostname !== 'discordapp.com')) {
      return false;
    }
    if (parsed.port || parsed.username || parsed.password) return false;
    const segs = parsed.pathname.split('/').filter(Boolean);
    return segs.length === 4 && segs[0] === 'api' && segs[1] === 'webhooks' && Boolean(segs[2]) && Boolean(segs[3]);
  } catch {
    return false;
  }
}

function extractWebhookSecrets(webhookUrl) {
  const raw = String(webhookUrl ?? '').trim();
  if (!raw) return [];
  const secrets = [raw];
  try {
    const parsed = new URL(raw);
    secrets.push(`${parsed.origin}${parsed.pathname}`);
    const segs = parsed.pathname.split('/').filter(Boolean);
    if (segs.length >= 4 && segs[3]) secrets.push(segs[3]);
  } catch {
    // Keep raw URL in redaction list even when URL parsing fails.
  }
  return secrets;
}

const cleanText = (value, maxLen) => truncateText(sanitizeReviewText(String(value ?? '')), maxLen);
const isHttpUrl = (value) => typeof value === 'string' && /^https?:\/\//i.test(value.trim());

function sanitizeEmbed(embed) {
  if (!embed || typeof embed !== 'object') return null;
  const out = {};
  if (typeof embed.title === 'string' && embed.title.trim()) out.title = cleanText(embed.title, 256);
  if (typeof embed.description === 'string' && embed.description.trim()) out.description = cleanText(embed.description, 4096);
  if (isHttpUrl(embed.url)) out.url = embed.url.trim();
  if (Number.isInteger(embed.color) && embed.color >= 0) out.color = embed.color;
  if (typeof embed.timestamp === 'string' && embed.timestamp.trim()) out.timestamp = embed.timestamp.trim();
  if (typeof embed.footer?.text === 'string' && embed.footer.text.trim()) {
    out.footer = { text: cleanText(embed.footer.text, 2048) };
  }
  if (typeof embed.author?.name === 'string' && embed.author.name.trim()) {
    out.author = {
      name: cleanText(embed.author.name, 256),
      ...(isHttpUrl(embed.author.url) ? { url: embed.author.url.trim() } : {}),
    };
  }
  if (Array.isArray(embed.fields) && embed.fields.length > 0) {
    const fields = embed.fields
      .filter((f) => f && typeof f === 'object')
      .slice(0, 25)
      .map((f) => ({
        name: cleanText(f.name, 256) || '-',
        value: cleanText(f.value, 1024) || '-',
        inline: Boolean(f.inline),
      }));
    if (fields.length > 0) out.fields = fields;
  }
  return out;
}

export async function sendDiscordEmbed({
  webhookUrl,
  username,
  embeds,
  fetchImpl = fetch,
  timeoutMs = 15_000,
  logger = console,
} = {}) {
  const rawUrl = String(webhookUrl ?? '').trim();
  if (!rawUrl) return { sent: false, reason: 'missing_webhook_url' };

  const secrets = extractWebhookSecrets(rawUrl);
  if (!isValidDiscordWebhookUrl(rawUrl)) {
    logger.warn(`[discord] 유효하지 않은 Discord 웹훅 URL이므로 전송을 건너뜁니다: ${redactSecrets(rawUrl, secrets)}`);
    return { sent: false, reason: 'invalid_webhook_url' };
  }

  const sanitizedEmbeds = (Array.isArray(embeds) ? embeds : []).slice(0, 10).map(sanitizeEmbed).filter(Boolean);
  if (sanitizedEmbeds.length === 0) return { sent: false, reason: 'empty_embeds' };

  const cleanUsername = cleanText(username, 80);
  const payload = {
    ...(cleanUsername ? { username: cleanUsername } : {}),
    allowed_mentions: { parse: [] },
    embeds: sanitizedEmbeds,
  };

  try {
    const res = await fetchImpl(rawUrl, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(timeoutMs),
    });
    if (!res.ok) {
      const safeErr = redactSecrets(await res.text().catch(() => ''), secrets).slice(0, 200);
      logger.warn(`[discord] 웹훅 전송 실패 (HTTP ${res.status}): ${safeErr}`);
      return { sent: false, reason: 'http_error', status: res.status };
    }
    return { sent: true, status: res.status };
  } catch (error) {
    logger.warn(`[discord] 웹훅 전송 중 오류 발생: ${redactSecrets(error?.message ?? error, secrets)}`);
    return { sent: false, reason: 'network_error' };
  }
}

export function buildReviewDiscordPayload({
  serviceBadges = [],
  prNumber,
  prTitle = '',
  prUrl = '',
  author = '',
  score = null,
  risk = '보통',
  verdict = '',
  reviewedFileCount = 0,
  findings = [],
  summary = '',
} = {}) {
  const list = Array.isArray(findings) ? findings : [];
  const criticalCount = list.filter((f) => f?.severity === 'Critical').length;
  const majorCount = list.filter((f) => f?.severity === 'Major').length;

  const color =
    verdict === '필수 수정 필요' || criticalCount >= 1
      ? DISCORD_COLORS.RED
      : verdict === '수정 후 머지 권장' || majorCount >= 1
        ? DISCORD_COLORS.YELLOW
        : DISCORD_COLORS.GREEN;

  const badge = resolveServiceBadge(serviceBadges);
  const safePrTitle = sanitizeReviewText(String(prTitle ?? ''));
  const safeSummary = sanitizeReviewText(String(summary ?? ''));
  const description = truncateText([safePrTitle ? `**${safePrTitle}**` : '', safeSummary].filter(Boolean).join('\n'), 300);

  const fields = [
    { name: '품질 점수', value: typeof score === 'number' ? `${score} / 10` : '평가 없음', inline: true },
    { name: '위험도', value: risk || '보통', inline: true },
    { name: '판정', value: verdict || '확인 필요', inline: true },
    { name: '지적 사항', value: `Critical ${criticalCount}, Major ${majorCount}`, inline: true },
    { name: '작성자', value: author ? `@${author}` : '알 수 없음', inline: true },
    { name: '검토 파일', value: `${Number.isFinite(reviewedFileCount) ? reviewedFileCount : 0}개`, inline: true },
  ];

  if (list.length > 0) {
    const topLines = list.slice(0, 3).map((item) => `- **[${item?.severity || 'Major'}]** ${cleanText(item?.title || '(제목 없음)', 150)}`);
    if (list.length > 3) topLines.push(`외 ${list.length - 3}건`);
    fields.push({ name: '주요 지적', value: truncateText(topLines.join('\n'), 1024), inline: false });
  }

  return {
    username: '요리조리 코드 리뷰',
    embeds: [
      sanitizeEmbed({
        title: `${badge} PR #${prNumber} 코드 리뷰 완료`,
        ...(prUrl ? { url: prUrl } : {}),
        description,
        color,
        fields,
        timestamp: new Date().toISOString(),
      }),
    ],
  };
}

export async function notifyDiscordReview({
  env = process.env,
  fetchImpl = fetch,
  logger = console,
  timeoutMs = 15_000,
  ...reviewMeta
} = {}) {
  const payload = buildReviewDiscordPayload(reviewMeta);
  const prReview = await sendDiscordEmbed({
    webhookUrl: env.DISCORD_WEBHOOK_PR_REVIEW,
    username: payload.username,
    embeds: payload.embeds,
    fetchImpl,
    timeoutMs,
    logger,
  });

  const findings = Array.isArray(reviewMeta.findings) ? reviewMeta.findings : [];
  const isUrgent = reviewMeta.verdict === '필수 수정 필요' || findings.some((f) => f?.severity === 'Critical');
  let ciAlert = null;
  if (isUrgent) {
    const badge = resolveServiceBadge(reviewMeta.serviceBadges);
    ciAlert = await sendDiscordEmbed({
      webhookUrl: env.DISCORD_WEBHOOK_CI_ALERT,
      username: '요리조리 긴급 리뷰 알림',
      embeds: [
        sanitizeEmbed({
          ...payload.embeds[0],
          title: `${badge} [긴급] PR #${reviewMeta.prNumber} 필수 수정 필요`,
          color: DISCORD_COLORS.RED,
        }),
      ],
      fetchImpl,
      timeoutMs,
      logger,
    });
  }

  return { prReview, ciAlert };
}
