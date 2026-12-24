import fs from 'node:fs';
import path from 'node:path';

import { CHUNK_TARGET_CHARS } from './core.mjs';
import {
  GITHUB_API_BASE,
  MAX_DIFF_CHARS,
  REVIEW_MARKER,
  REVIEW_MARKER_PREFIX,
  escapeUntrustedTag,
  fetchAllGithubPages,
  githubGraphql,
  githubRequest,
  normalizeRepoPath,
} from './shared.mjs';

export const MAX_FULL_FILE_CHARS = 10_000;
export const TOTAL_FILE_CONTEXT_BUDGET = 32_000;
export const ONE_HOP_BUDGET = 12_000;
export const HUNK_WINDOW_LINES = 40;
export { CHUNK_TARGET_CHARS };
export const MAX_CHUNKS = 3;
const MAX_LINKED_ISSUES = 3;
const MAX_ISSUE_BODY_CHARS = 1_200;
const MAX_DISCUSSIONS_CHARS = 6_000;

const EXCLUDED_BASENAMES = new Set(['gradle.lockfile', '.terraform.lock.hcl', 'package-lock.json']);
const EXCLUDED_EXTENSIONS = new Set([
  '.lock', '.jar', '.class', '.png', '.jpg', '.jpeg', '.webp', '.gif', '.svg', '.excalidraw',
]);

const makeDiffTruncationNotice = (maxChars) =>
  `\n... (전체 diff가 ${maxChars.toLocaleString('en-US')}자를 초과하여 이후 내용이 생략되었습니다)`;

export function isExcludedFile(filename) {
  if (typeof filename !== 'string' || !filename.trim()) return true;
  const segments = filename.replace(/\\/g, '/').replace(/^\.\//, '').split('/');
  const lowerBase = segments[segments.length - 1].toLowerCase();
  if (EXCLUDED_BASENAMES.has(lowerBase)) return true;
  if (segments.slice(0, -1).some((s) => s === 'build' || s === 'dist')) return true;
  return EXCLUDED_EXTENSIONS.has(path.posix.extname(lowerBase));
}

export function parsePatch(patch) {
  const validLines = new Set();
  const rightLines = new Map();
  const hunks = [];
  const annotatedLines = [];
  if (typeof patch !== 'string' || !patch) return { validLines, rightLines, hunks, annotated: '' };

  let newLine = 0;
  let inHunk = false;
  for (const line of patch.split(/\r?\n/)) {
    const hunk = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@/.exec(line);
    if (hunk) {
      newLine = Number.parseInt(hunk[1], 10);
      const count = hunk[2] !== undefined ? Number.parseInt(hunk[2], 10) : 1;
      hunks.push({ start: newLine, end: newLine + Math.max(count, 1) - 1 });
      inHunk = true;
      annotatedLines.push(line);
      continue;
    }
    if (!inHunk || !line) continue;
    const prefix = line[0];
    if (prefix === '+' || prefix === ' ') {
      validLines.add(newLine);
      rightLines.set(newLine, line.slice(1));
      annotatedLines.push(`[L${newLine}] ${line}`);
      newLine += 1;
    } else if (prefix === '-') {
      annotatedLines.push(`[DEL] ${line}`);
    } else if (prefix === '\\') {
      annotatedLines.push(line);
    }
  }
  return { validLines, rightLines, hunks, annotated: annotatedLines.join('\n') };
}

export function parseValidRightLines(patch) {
  return parsePatch(patch).validLines;
}

function truncatePatchSectionSafely(header, annotated, maxLen) {
  if (maxLen <= 0) return '';
  if (header.length + annotated.length <= maxLen) return `${header}${annotated}\n`;
  const remainingForBody = maxLen - header.length;
  if (remainingForBody <= 0) return '';
  const bodySlice = annotated.slice(0, remainingForBody);
  const lastNewline = bodySlice.lastIndexOf('\n');
  const cleanBody = lastNewline > 0 ? bodySlice.slice(0, lastNewline) : bodySlice;
  return cleanBody.trim() ? `${header}${cleanBody}\n` : '';
}

export function buildDiffContext(files, maxChars = MAX_DIFF_CHARS) {
  const validLinesByPath = new Map();
  const rightLinesByPath = new Map();
  const sections = [];
  const omittedPaths = [];
  let totalLength = 0;
  let truncated = false;
  const truncationNotice = makeDiffTruncationNotice(maxChars);
  const budget = Math.max(0, maxChars - truncationNotice.length);

  for (const file of files ?? []) {
    if (!file || isExcludedFile(file.filename) || typeof file.patch !== 'string' || !file.patch) continue;
    const { validLines, rightLines, annotated } = parsePatch(file.patch);
    validLinesByPath.set(file.filename, validLines);
    rightLinesByPath.set(file.filename, rightLines);
    if (!annotated.trim()) continue;
    if (truncated) {
      omittedPaths.push(file.filename);
      continue;
    }

    const header = `### File: ${file.filename} (${file.status ?? 'modified'})\n`;
    const section = `${header}${annotated}\n`;
    const sepLen = sections.length > 0 ? 1 : 0;
    if (totalLength + sepLen + section.length > budget) {
      const remaining = Math.max(0, budget - totalLength - sepLen);
      const clipped = truncatePatchSectionSafely(header, annotated, remaining);
      if (clipped) sections.push(clipped);
      if (sections.length > 0) sections.push(truncationNotice.trimStart());
      omittedPaths.push(file.filename);
      truncated = true;
    } else {
      sections.push(section);
      totalLength += sepLen + section.length;
    }
  }

  return {
    diffText: sections.join('\n'),
    validLinesByPath,
    rightLinesByPath,
    reviewableCount: validLinesByPath.size,
    truncated,
    omittedPaths,
  };
}

export const buildDiffPayload = buildDiffContext;

export function formatReviewMarker(headSha = '') {
  const sha = typeof headSha === 'string' ? headSha.trim() : '';
  return /^[0-9a-f]{7,40}$/i.test(sha) ? `<!-- yorijori-code-review sha:${sha} -->` : REVIEW_MARKER;
}

export function parseLastReviewedSha(commentBody) {
  if (typeof commentBody !== 'string') return null;
  const match = /^<!--\s*yorijori-code-review(?:\s+sha:([0-9a-f]{7,40}))?\s*-->/i.exec(commentBody.trimStart());
  return match?.[1] ?? null;
}

export function isSummaryComment(comment) {
  if (!comment || typeof comment.body !== 'string') return false;
  const isBot = !comment.user || comment.user.type === 'Bot' || comment.user.login === 'github-actions[bot]';
  return isBot && comment.body.trimStart().startsWith(REVIEW_MARKER_PREFIX);
}

export async function fetchIncrementalFiles({ repository, baseSha, headSha, token, fetchImpl = fetch, logger = console }) {
  if (!baseSha || !headSha || baseSha === headSha) return null;
  try {
    const url = `${GITHUB_API_BASE}/repos/${repository}/compare/${encodeURIComponent(baseSha)}...${encodeURIComponent(headSha)}`;
    const res = await githubRequest({ url, token, fetchImpl });
    if (!res.ok) {
      logger.warn(`[code-review] 증분 Compare 조회 실패 (HTTP ${res.status}): 전체 PR diff로 폴백합니다.`);
      return null;
    }
    const data = await res.json();
    if (data?.status === 'diverged' || data?.status === 'behind' || !Array.isArray(data?.files)) {
      logger.warn(`[code-review] 증분 Compare 상태(${data?.status ?? 'unknown'}): 전체 PR diff로 폴백합니다.`);
      return null;
    }
    const hasMergeCommit =
      Array.isArray(data?.commits) &&
      data.commits.some((c) => Array.isArray(c?.parents) && c.parents.length > 1);
    if (hasMergeCommit) {
      logger.warn('[code-review] 증분 Compare 범위에 병합 커밋이 포함되어 전체 PR diff로 폴백합니다.');
      return null;
    }
    return data.files;
  } catch (error) {
    logger.warn(`[code-review] 증분 Compare 오류(${error?.message ?? error}): 전체 PR diff로 폴백합니다.`);
    return null;
  }
}

function filterPatchHunksByValidLines(patch, prValidLines) {
  if (typeof patch !== 'string' || !patch || !(prValidLines instanceof Set) || prValidLines.size === 0) {
    return '';
  }
  const lines = patch.split(/\r?\n/);
  const keptHunks = [];
  let currentHunk = null;
  let currentHasOverlap = false;
  let newLine = 0;

  const flush = () => {
    if (currentHunk && currentHasOverlap) keptHunks.push(currentHunk.join('\n'));
  };

  for (const line of lines) {
    const hunkMatch = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(line);
    if (hunkMatch) {
      flush();
      currentHunk = [line];
      currentHasOverlap = false;
      newLine = Number.parseInt(hunkMatch[1], 10);
      continue;
    }
    if (!currentHunk) continue;
    currentHunk.push(line);
    if (line.startsWith('+') || line.startsWith(' ')) {
      if (prValidLines.has(newLine)) currentHasOverlap = true;
      newLine += 1;
    }
  }
  flush();
  return keptHunks.join('\n');
}

export function filterIncrementalFilesToPr(incrementalFiles = [], prFiles = [], prValidLinesByPath = new Map()) {
  const prPathSet = new Set((prFiles ?? []).map((f) => f?.filename).filter(Boolean));
  const filtered = [];

  for (const file of incrementalFiles ?? []) {
    if (!file || !prPathSet.has(file.filename) || isExcludedFile(file.filename)) continue;
    const prValidLines = prValidLinesByPath.get(file.filename);
    if (!prValidLines || prValidLines.size === 0) continue;
    const filteredPatch = filterPatchHunksByValidLines(file.patch, prValidLines);
    if (!filteredPatch) continue;
    filtered.push({ ...file, patch: filteredPatch });
  }
  return filtered;
}

function resolveModuleGroup(filename) {
  const normalized = normalizeRepoPath(filename);
  const parts = normalized.split('/');
  if (parts.length <= 1) return 'root';
  if (parts[0] === '.github') return '.github';
  return parts[0];
}

export function chunkReviewFiles(files, targetChars = CHUNK_TARGET_CHARS, maxChunks = MAX_CHUNKS) {
  const reviewable = (files ?? []).filter(
    (f) => f && !isExcludedFile(f.filename) && typeof f.patch === 'string' && f.patch.trim().length > 0,
  );
  if (reviewable.length === 0) return [];

  const fileSizes = new Map();
  let totalSize = 0;
  for (const file of reviewable) {
    const size = parsePatch(file.patch).annotated.length + file.filename.length + 40;
    fileSizes.set(file.filename, size);
    totalSize += size;
  }

  if (totalSize <= targetChars || maxChunks <= 1) return [reviewable];

  const groups = new Map();
  for (const file of reviewable) {
    const group = resolveModuleGroup(file.filename);
    if (!groups.has(group)) groups.set(group, { files: [], size: 0 });
    const entry = groups.get(group);
    entry.files.push(file);
    entry.size += fileSizes.get(file.filename) ?? 0;
  }

  const orderedGroups = [...groups.values()].sort((a, b) => b.size - a.size);
  const effectiveMaxChunks = Math.min(maxChunks, Math.max(1, orderedGroups.length));
  const chunks = Array.from({ length: effectiveMaxChunks }, () => ({ files: [], size: 0 }));

  for (const group of orderedGroups) {
    // Pack largest module groups into the lightest chunk (greedy LPT balancing)
    chunks.sort((a, b) => a.size - b.size);
    chunks[0].files.push(...group.files);
    chunks[0].size += group.size;
  }

  return chunks.map((c) => c.files).filter((list) => list.length > 0);
}

export function safeReadLocalFile(repoRoot, relPath) {
  if (!repoRoot || typeof relPath !== 'string' || !relPath.trim()) return null;
  const normalized = normalizeRepoPath(relPath);
  if (!normalized || normalized.startsWith('..') || isExcludedFile(normalized)) return null;
  const rootAbs = path.resolve(repoRoot);
  const fullPath = path.resolve(rootAbs, normalized);
  if (fullPath !== rootAbs && !fullPath.startsWith(rootAbs + path.sep)) return null;
  try {
    const stat = fs.statSync(fullPath);
    if (!stat.isFile() || stat.size > 512_000) return null;
    const raw = fs.readFileSync(fullPath, 'utf8');
    if (raw.includes('\u0000')) return null;
    return raw;
  } catch {
    return null;
  }
}

function mergeRanges(ranges) {
  if (ranges.length === 0) return [];
  const sorted = [...ranges].sort((a, b) => a.start - b.start);
  const merged = [sorted[0]];
  for (let i = 1; i < sorted.length; i += 1) {
    const prev = merged[merged.length - 1];
    const curr = sorted[i];
    if (curr.start <= prev.end + 1) {
      prev.end = Math.max(prev.end, curr.end);
    } else {
      merged.push({ ...curr });
    }
  }
  return merged;
}

export function extractFileContextSlice(content, patch = '', maxChars = MAX_FULL_FILE_CHARS) {
  if (typeof content !== 'string' || !content) return { text: '', truncated: false };
  if (content.length <= maxChars) return { text: content, truncated: false };

  const lines = content.split(/\r?\n/);
  const { hunks } = parsePatch(patch);
  const headerMaxChars = Math.max(200, Math.floor(maxChars * 0.25));
  const headerLines = [];
  let headerLen = 0;
  for (let i = 0; i < Math.min(lines.length, 40); i += 1) {
    const nextLen = headerLen + lines[i].length + 1;
    if (headerLines.length > 0 && nextLen > headerMaxChars) break;
    headerLines.push(lines[i]);
    headerLen = nextLen;
  }

  const hunkRanges = mergeRanges(
    hunks.map((hunk) => ({
      start: Math.max(1, hunk.start - HUNK_WINDOW_LINES),
      end: Math.min(lines.length, hunk.end + HUNK_WINDOW_LINES),
      anchor: hunk.start,
    })),
  );

  const blocks = [];
  let used = 0;

  if (headerLines.length > 0) {
    const headerBlock = `// --- Lines 1..${headerLines.length} ---\n${headerLines.join('\n')}`;
    blocks.push(headerBlock);
    used += headerBlock.length + 1;
  }

  for (const range of hunkRanges) {
    const start = Math.max(range.start, headerLines.length + 1);
    if (start > range.end) continue;
    const remaining = maxChars - used;
    if (remaining <= 80) break;

    let sliceStart = start;
    let sliceEnd = range.end;
    let snippet = lines.slice(sliceStart - 1, sliceEnd).join('\n');
    let block = `// --- Lines ${sliceStart}..${sliceEnd} ---\n${snippet}`;

    // If ±40 window exceeds remaining budget, narrow symmetrically around the hunk start so changed lines stay included.
    if (block.length > remaining && Number.isInteger(range.anchor)) {
      let acc = 40;
      const anchorIdx = Math.min(sliceEnd, Math.max(sliceStart, range.anchor)) - 1;
      let lo = anchorIdx;
      let hi = anchorIdx;
      acc += lines[anchorIdx].length + 1;
      while (acc < remaining - 40 && (lo > sliceStart - 1 || hi < sliceEnd - 1)) {
        if (hi < sliceEnd - 1) {
          const next = lines[hi + 1];
          if (acc + next.length + 1 <= remaining - 40) {
            hi += 1;
            acc += next.length + 1;
          } else {
            break;
          }
        }
        if (lo > sliceStart - 1) {
          const prev = lines[lo - 1];
          if (acc + prev.length + 1 <= remaining - 40) {
            lo -= 1;
            acc += prev.length + 1;
          } else {
            break;
          }
        }
      }
      sliceStart = lo + 1;
      sliceEnd = hi + 1;
      snippet = lines.slice(sliceStart - 1, sliceEnd).join('\n');
      block = `// --- Lines ${sliceStart}..${sliceEnd} ---\n${snippet}`;
    }

    if (block.length > remaining) {
      blocks.push(`${block.slice(0, remaining)}\n// ... (생략)`);
      break;
    }
    blocks.push(block);
    used += block.length + 1;
  }

  return { text: blocks.join('\n'), truncated: true };
}

export function collectLocalFileContexts({
  files = [],
  repoRoot = process.cwd(),
  maxFileChars = MAX_FULL_FILE_CHARS,
  totalBudget = TOTAL_FILE_CONTEXT_BUDGET,
} = {}) {
  const fileContexts = [];
  const fullFileMap = new Map();
  let used = 0;

  for (const file of files) {
    if (!file || isExcludedFile(file.filename) || file.status === 'removed') continue;
    const raw = safeReadLocalFile(repoRoot, file.filename);
    if (!raw) continue;

    const remainingBudget = totalBudget - used;
    if (remainingBudget <= 200) break;

    const effectiveMax = Math.min(maxFileChars, remainingBudget);
    const { text, truncated } = extractFileContextSlice(raw, file.patch ?? '', effectiveMax);
    if (!text) continue;

    fileContexts.push({ path: file.filename, content: text, truncated });
    fullFileMap.set(file.filename, text);
    used += text.length + file.filename.length + 32;
  }

  const formatted = fileContexts
    .map((f) => `### Context File: ${f.path}${f.truncated ? ' (발췌)' : ' (전체)'}\n${f.content}`)
    .join('\n\n');

  return { fileContexts, fullFileMap, text: formatted };
}

function extractJavaSignatureSummary(content, maxChars = 2_500) {
  if (content.length <= maxChars) return content;
  const kept = [];
  for (const line of content.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (
      /^package\s+/.test(trimmed) ||
      /^@\w+/.test(trimmed) ||
      /^(?:public|protected|private)?\s*(?:abstract\s+|final\s+|static\s+)?(?:class|interface|record|enum)\s+/.test(trimmed) ||
      /^(?:public|protected|private)\s+[\w<>[\], ?]+\s+\w+\s*(?:\(|;|=)/.test(trimmed)
    ) {
      kept.push(line);
    }
  }
  const summary = kept.join('\n');
  return summary.length > maxChars ? `${summary.slice(0, maxChars)}\n// ... (생략)` : summary;
}

function listFilesInDir(repoRoot, relDir, filterFn) {
  const rootAbs = path.resolve(repoRoot);
  const dirAbs = path.resolve(rootAbs, relDir);
  if (!dirAbs.startsWith(rootAbs + path.sep) && dirAbs !== rootAbs) return [];
  try {
    return fs
      .readdirSync(dirAbs)
      .filter((name) => filterFn(name))
      .sort()
      .map((name) => path.posix.join(relDir.replace(/\\/g, '/'), name));
  } catch {
    return [];
  }
}

export function collectOneHopContext({ files = [], repoRoot = process.cwd(), totalBudget = ONE_HOP_BUDGET } = {}) {
  const changedSet = new Set((files ?? []).map((f) => normalizeRepoPath(f?.filename)).filter(Boolean));
  const candidatePaths = new Set();
  const touchedModules = new Set();
  let touchedGithub = false;

  for (const file of files ?? []) {
    const relPath = normalizeRepoPath(file?.filename);
    if (!relPath || isExcludedFile(relPath)) continue;

    const topDir = relPath.split('/')[0];
    if (topDir === '.github') {
      touchedGithub = true;
    } else if (topDir && !['docs', 'infra', 'docker', 'gradle'].includes(topDir) && relPath.includes('/')) {
      touchedModules.add(topDir);
    }

    const content = safeReadLocalFile(repoRoot, relPath) ?? file.patch ?? '';

    if (relPath.endsWith('.java')) {
      const importRegex = /^\s*\+?\s*import\s+(?:static\s+)?(com\.yorijori\.[A-Za-z0-9_.]+)\s*;/gm;
      for (const match of content.matchAll(importRegex)) {
        const fqcn = match[1];
        if (fqcn.endsWith('.*')) continue;
        const segments = fqcn.split('.');
        // Handle static member import: com.yorijori.pkg.ClassName.MEMBER
        const classSegments =
          segments.length >= 2 && /^[A-Z]/.test(segments[segments.length - 2]) ? segments.slice(0, -1) : segments;
        const javaRel = `${classSegments.join('/')}.java`;
        for (const baseMod of [topDir, 'common']) {
          if (!baseMod) continue;
          const candidate = path.posix.join(baseMod, 'src/main/java', javaRel);
          if (!changedSet.has(candidate)) candidatePaths.add(candidate);
        }
      }
    }

    if (relPath.endsWith('.py')) {
      const pyFromRegex = /^\s*\+?\s*from\s+(app(?:\.[A-Za-z0-9_]+)+)\s+import\s+/gm;
      for (const match of content.matchAll(pyFromRegex)) {
        const modPath = match[1].replace(/\./g, '/');
        const serviceRoot = topDir || 'combination-service';
        for (const suffix of ['.py', '/__init__.py']) {
          const candidate = path.posix.join(serviceRoot, `${modPath}${suffix}`);
          if (!changedSet.has(candidate)) candidatePaths.add(candidate);
        }
      }
      const pyRelRegex = /^\s*\+?\s*from\s+\.([A-Za-z0-9_.]+)\s+import\s+/gm;
      const pyDir = path.posix.dirname(relPath);
      for (const match of content.matchAll(pyRelRegex)) {
        const modPath = match[1].replace(/\./g, '/');
        for (const suffix of ['.py', '/__init__.py']) {
          const candidate = path.posix.join(pyDir, `${modPath}${suffix}`);
          if (!changedSet.has(candidate)) candidatePaths.add(candidate);
        }
      }
    }
  }

  for (const mod of touchedModules) {
    for (const resDir of [`${mod}/src/main/resources`, `${mod}/src/test/resources`]) {
      for (const cfg of listFilesInDir(repoRoot, resDir, (n) => /^application.*\.(?:ya?ml|properties)$/i.test(n))) {
        if (!changedSet.has(cfg)) candidatePaths.add(cfg);
      }
    }
    for (const buildFile of [`${mod}/build.gradle`, `${mod}/requirements.txt`, `${mod}/pyproject.toml`]) {
      if (!changedSet.has(buildFile)) candidatePaths.add(buildFile);
    }
  }

  if (touchedGithub) {
    for (const wf of listFilesInDir(repoRoot, '.github/workflows', (n) => /\.ya?ml$/i.test(n))) {
      if (!changedSet.has(wf)) candidatePaths.add(wf);
    }
  }

  const references = [];
  let used = 0;

  for (const relPath of candidatePaths) {
    const raw = safeReadLocalFile(repoRoot, relPath);
    if (!raw) continue;
    const remaining = totalBudget - used;
    if (remaining <= 200) break;

    let snippet = raw;
    if (relPath.endsWith('.java') && raw.length > 3_000) {
      snippet = extractJavaSignatureSummary(raw, Math.min(2_500, remaining));
    } else if (raw.length > Math.min(3_500, remaining)) {
      snippet = `${raw.slice(0, Math.min(3_500, remaining))}\n... (생략)`;
    }
    references.push({ path: relPath, content: snippet });
    used += snippet.length + relPath.length + 32;
  }

  const text = references.map((r) => `### Reference: ${r.path}\n${r.content}`).join('\n\n');
  return { references, text };
}

export function extractDependencySummary({ files = [], repoRoot = process.cwd() } = {}) {
  const lines = [];

  const rootBuild = safeReadLocalFile(repoRoot, 'build.gradle');
  if (rootBuild) {
    const javaMatch = /JavaLanguageVersion\.of\((\d+)\)/.exec(rootBuild);
    if (javaMatch) lines.push(`- Java: ${javaMatch[1]}`);
  }

  const versionCatalog = safeReadLocalFile(repoRoot, 'gradle/libs.versions.toml');
  if (versionCatalog) {
    const sbMatch = /springBoot\s*=\s*["']([^"']+)["']/.exec(versionCatalog);
    const scMatch = /springCloud\s*=\s*["']([^"']+)["']/.exec(versionCatalog);
    if (sbMatch) lines.push(`- Spring Boot: ${sbMatch[1]}`);
    if (scMatch) lines.push(`- Spring Cloud: ${scMatch[1]}`);
  }

  const compose = safeReadLocalFile(repoRoot, 'docker-compose.local.yml');
  if (compose) {
    const pgMatch = /image:\s*postgres:([^\s]+)/.exec(compose);
    const valkeyMatch = /image:\s*valkey\/valkey:([^\s]+)/.exec(compose);
    if (pgMatch) lines.push(`- PostgreSQL image: postgres:${pgMatch[1]}`);
    if (valkeyMatch) lines.push(`- Valkey image: valkey/valkey:${valkeyMatch[1]}`);
  }

  const touchedModules = new Set(
    (files ?? [])
      .map((f) => normalizeRepoPath(f?.filename).split('/')[0])
      .filter((m) => m && !['.github', 'docs', 'infra', 'docker', 'gradle'].includes(m)),
  );

  for (const mod of touchedModules) {
    const modGradle = safeReadLocalFile(repoRoot, `${mod}/build.gradle`);
    if (modGradle) {
      const deps = [...modGradle.matchAll(/libs\.([a-z0-9_.]+)/gi)]
        .map((m) => m[1])
        .filter((d) => /resilience4j|flyway|postgresql|redis|jpa|gateway|openfeign|eureka|actuator/i.test(d));
      if (deps.length > 0) {
        lines.push(`- ${mod} 주요 의존성: ${[...new Set(deps)].join(', ')}`);
      }
    }
    const reqs = safeReadLocalFile(repoRoot, `${mod}/requirements.txt`);
    if (reqs) {
      const pins = reqs
        .split(/\r?\n/)
        .map((l) => l.trim())
        .filter((l) => l && !l.startsWith('#'))
        .slice(0, 12);
      if (pins.length > 0) lines.push(`- ${mod} Python 패키지: ${pins.join(', ')}`);
    }
  }

  return lines.join('\n').slice(0, 1_500);
}

export function parseLinkedIssueNumbers(prBody) {
  if (typeof prBody !== 'string' || !prBody) return [];
  const nums = [];
  const seen = new Set();
  for (const match of prBody.matchAll(/(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?)\s+#(\d+)/gi)) {
    const num = Number.parseInt(match[1], 10);
    if (Number.isInteger(num) && num > 0 && !seen.has(num)) {
      seen.add(num);
      nums.push(num);
      if (nums.length >= MAX_LINKED_ISSUES) break;
    }
  }
  return nums;
}

export async function fetchLinkedIssues({ repository, prBody, token, fetchImpl = fetch, logger = console }) {
  const issueNumbers = parseLinkedIssueNumbers(prBody);
  if (issueNumbers.length === 0) return { issues: [], text: '' };

  const issues = [];
  for (const num of issueNumbers) {
    try {
      const res = await githubRequest({
        url: `${GITHUB_API_BASE}/repos/${repository}/issues/${num}`,
        token,
        fetchImpl,
      });
      if (!res.ok) continue;
      const issue = await res.json();
      if (issue?.pull_request) continue;
      const body = String(issue?.body ?? '').trim().slice(0, MAX_ISSUE_BODY_CHARS);
      issues.push({ number: num, title: String(issue?.title ?? '').trim(), body });
    } catch (error) {
      logger.warn(`[code-review] 연결 이슈 #${num} 조회 생략: ${error?.message ?? error}`);
    }
  }

  const text = issues
    .map((i) => `- Issue #${i.number}: ${i.title}\n${i.body || '(본문 없음)'}`)
    .join('\n\n');

  return { issues, text };
}

const REVIEW_THREADS_QUERY = `
query($owner: String!, $name: String!, $prNumber: Int!) {
  repository(owner: $owner, name: $name) {
    pullRequest(number: $prNumber) {
      reviewThreads(first: 50) {
        nodes {
          isResolved
          path
          line
          originalLine
          comments(first: 20) {
            nodes {
              databaseId
              body
              author { login }
            }
          }
        }
      }
    }
  }
}
`;

function reconstructThreadsFromRest(reviewComments) {
  const byId = new Map();
  const repliesByRoot = new Map();
  const roots = [];

  for (const comment of reviewComments ?? []) {
    if (!comment?.id) continue;
    byId.set(comment.id, comment);
  }
  for (const comment of reviewComments ?? []) {
    if (!comment?.id) continue;
    if (comment.in_reply_to_id && byId.has(comment.in_reply_to_id)) {
      const list = repliesByRoot.get(comment.in_reply_to_id) ?? [];
      list.push(comment);
      repliesByRoot.set(comment.in_reply_to_id, list);
    } else {
      roots.push(comment);
    }
  }

  return roots.map((root) => {
    const replies = repliesByRoot.get(root.id) ?? [];
    return {
      isResolved: false,
      path: root.path ?? '',
      line: root.line ?? root.original_line ?? null,
      comments: [root, ...replies].map((c) => ({
        id: c.id,
        author: c.user?.login ?? 'unknown',
        body: String(c.body ?? '').trim(),
      })),
    };
  });
}

export async function fetchPrDiscussions({
  repository,
  prNumber,
  token,
  fetchImpl = fetch,
  existingReviewComments = null,
  existingIssueComments = null,
  logger = console,
}) {
  let threads = [];
  let source = 'graphql';

  const [owner, name] = String(repository ?? '').split('/');
  if (owner && name) {
    try {
      const data = await githubGraphql({
        query: REVIEW_THREADS_QUERY,
        variables: { owner, name, prNumber },
        token,
        fetchImpl,
      });
      const nodes = data?.repository?.pullRequest?.reviewThreads?.nodes;
      if (Array.isArray(nodes)) {
        threads = nodes
          .filter(Boolean)
          .map((t) => ({
            isResolved: Boolean(t.isResolved),
            path: t.path ?? '',
            line: t.line ?? t.originalLine ?? null,
            comments: (t.comments?.nodes ?? [])
              .filter(Boolean)
              .map((c) => ({
                id: c.databaseId ?? null,
                author: c.author?.login ?? 'unknown',
                body: String(c.body ?? '').trim(),
              })),
          }));
      } else {
        throw new Error('reviewThreads 응답 구조가 비어 있습니다.');
      }
    } catch (error) {
      source = 'rest_fallback';
      logger.warn(`[code-review] GraphQL 스레드 조회 실패, REST 폴백 사용: ${error?.message ?? error}`);
      let restComments = existingReviewComments;
      if (!Array.isArray(restComments)) {
        try {
          restComments = await fetchAllGithubPages({
            baseUrl: `${GITHUB_API_BASE}/repos/${repository}/pulls/${prNumber}/comments`,
            token,
            fetchImpl,
          });
        } catch {
          restComments = [];
        }
      }
      threads = reconstructThreadsFromRest(restComments);
    }
  }

  let issueComments = existingIssueComments;
  if (!Array.isArray(issueComments)) {
    try {
      issueComments = await fetchAllGithubPages({
        baseUrl: `${GITHUB_API_BASE}/repos/${repository}/issues/${prNumber}/comments`,
        token,
        fetchImpl,
      });
    } catch {
      issueComments = [];
    }
  }

  const teammateIssueComments = (issueComments ?? [])
    .filter((c) => c && !isSummaryComment(c) && typeof c.body === 'string' && c.body.trim())
    .map((c) => ({
      author: c.user?.login ?? 'unknown',
      body: c.body.trim(),
    }));

  const parts = [];
  for (const thread of threads) {
    if (!thread.comments || thread.comments.length === 0) continue;
    const loc = thread.path ? `${thread.path}${thread.line ? `:${thread.line}` : ''}` : '전반';
    const statusLabel = thread.isResolved ? '[해결됨]' : '[진행중]';
    const entries = thread.comments.map((c) => `  - @${c.author}: ${c.body.slice(0, 400)}`);
    parts.push(`- 스레드 ${statusLabel} ${loc}\n${entries.join('\n')}`);
  }

  for (const ic of teammateIssueComments) {
    parts.push(`- PR 코멘트 @${ic.author}: ${ic.body.slice(0, 500)}`);
  }

  const text = parts.join('\n').slice(0, MAX_DISCUSSIONS_CHARS);
  return { threads, teammateIssueComments, source, text };
}

export async function fetchRemoteFileContent({ repository, filePath, ref, token, fetchImpl = fetch, maxChars = MAX_FULL_FILE_CHARS }) {
  const normalized = normalizeRepoPath(filePath);
  if (!repository || !normalized || !ref) return null;
  try {
    const encodedPath = normalized.split('/').map(encodeURIComponent).join('/');
    const url = `${GITHUB_API_BASE}/repos/${repository}/contents/${encodedPath}?ref=${encodeURIComponent(ref)}`;
    const res = await githubRequest({ url, token, fetchImpl });
    if (!res.ok) return null;
    const data = await res.json();
    if (typeof data?.content !== 'string') return null;
    const decoded = Buffer.from(data.content.replace(/\n/g, ''), 'base64').toString('utf8');
    return decoded.length > maxChars ? decoded.slice(0, maxChars) : decoded;
  } catch {
    return null;
  }
}

export function buildUserPrompt({
  title,
  body,
  diffText,
  dependencySummary = '',
  linkedIssuesText = '',
  discussionsText = '',
  memoryContext = '',
  localFilesText = '',
  oneHopText = '',
  scopeNote = '',
}) {
  const sections = [
    '아래 <untrusted_pr_data>의 변경 사항과 컨텍스트를 검토하고 지정된 JSON 스키마로 응답하세요.',
    '<untrusted_pr_data>',
    `PR 제목: ${escapeUntrustedTag(title || '(제목 없음)')}`,
    'PR 본문:',
    escapeUntrustedTag(body || '(본문 없음)'),
  ];

  if (scopeNote) sections.push('', scopeNote);
  if (dependencySummary) {
    sections.push('', '실제 프로젝트 의존성 및 런타임 버전:', escapeUntrustedTag(dependencySummary));
  }
  if (linkedIssuesText) {
    sections.push('', '연결된 이슈:', escapeUntrustedTag(linkedIssuesText));
  }
  if (discussionsText) {
    sections.push('', 'PR 기존 논의 및 작성자 의도:', escapeUntrustedTag(discussionsText));
  }
  if (memoryContext) {
    sections.push('', '팀 리뷰 가이드라인 및 학습 메모리:', escapeUntrustedTag(memoryContext));
  }
  if (localFilesText) {
    sections.push('', '변경 파일 전체/인접 컨텍스트:', escapeUntrustedTag(localFilesText));
  }
  if (oneHopText) {
    sections.push('', '참조 파일 및 형제 설정 컨텍스트:', escapeUntrustedTag(oneHopText));
  }

  sections.push('', '변경 Diff:', escapeUntrustedTag(diffText), '</untrusted_pr_data>');
  return sections.join('\n');
}
