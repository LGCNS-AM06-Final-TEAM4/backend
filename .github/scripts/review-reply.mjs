import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

import { runCodeReview } from './code-review.mjs';
import { handleReviewReply } from './review/reply.mjs';
import { redactSecrets } from './review/shared.mjs';

export async function runReplyFromEnv({ env = process.env, fetchImpl = fetch, logger = console } = {}) {
  const eventName = String(env.GITHUB_EVENT_NAME ?? '').trim();
  const eventPath = String(env.GITHUB_EVENT_PATH ?? '').trim();
  if (!eventName || !eventPath) {
    logger.warn('[review-reply] GITHUB_EVENT_NAME 또는 GITHUB_EVENT_PATH가 없어 종료합니다.');
    return { status: 'skipped', reason: 'missing_event_context', llmCalls: 0 };
  }

  const rawPayload = fs.readFileSync(eventPath, 'utf8');
  const payload = JSON.parse(rawPayload);

  return handleReviewReply({
    eventName,
    payload,
    env,
    fetchImpl,
    logger,
    runCodeReviewImpl: runCodeReview,
  });
}

const isDirectRun =
  Boolean(process.argv[1]) &&
  path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));

if (isDirectRun) {
  try {
    await runReplyFromEnv();
  } catch (error) {
    const safeMsg = redactSecrets(error?.message ?? error, [
      process.env.ORCAROUTER_API_KEY,
      process.env.OPENROUTER_API_KEY,
      process.env.GITHUB_TOKEN,
    ]);
    console.error(`[review-reply] 치명적 오류: ${safeMsg}`);
    process.exitCode = 1;
  }
}
