// 프론트엔드와 백엔드 저장소가 같은 내용으로 두는 파일이다. 한쪽을 고치면 다른 쪽도 그대로 맞춘다.

export const INTERACTION_GUIDE =
  '> 지적이 맞지 않으면 그 코멘트에 답글로 이유를 남겨 주세요. PR 댓글로 `/review`(전체 다시 검토), `/learn 규칙`(앞으로 제외), `/forget L-001`(규칙 취소)도 쓸 수 있습니다.';
const DUPLICATE_LINE_DISTANCE = 3;
const SAME_MEANING_RATIO = 0.6;

/** needle의 낱말 가운데 text에 나오는 비율. 조사가 달라도 맞도록 세 글자 이상은 끝 글자를 뺀다. */
function wordOverlap(needle, text) {
  const words = String(needle ?? '')
    .toLowerCase()
    .split(/[^\p{L}\p{N}_-]+/u)
    .filter((word) => word.length >= 2);
  if (words.length < 2) return 0;
  const haystack = String(text ?? '').toLowerCase();
  const hits = words.filter((word) =>
    haystack.includes(word.length > 2 ? word.slice(0, -1) : word),
  );
  return hits.length / words.length;
}

const squash = (text) =>
  String(text ?? '')
    .replace(/[^\p{L}\p{N}]+/gu, '')
    .toLowerCase();

function sameTitle(a, b) {
  return (
    squash(a) === squash(b) || Math.max(wordOverlap(a, b), wordOverlap(b, a)) >= SAME_MEANING_RATIO
  );
}

/** 2차 검증에서 기각되거나 참고 사항으로 내려간 후보 */
function findRejected(candidates, kept) {
  return candidates.filter(
    (item) =>
      item.severity !== 'Minor' &&
      !kept.some((k) => k.path === item.path && k.line === item.line && k.title === item.title),
  );
}

/** 확정된 지적으로 점수, 위험도, 판정을 맞춘다. 다 보지 못했으면 통과라고 단정하지 않는다. */
export function assessReview({ score, risk = '보통', kept = [], incomplete = false }) {
  const clamp = (min, max, fallback) =>
    Number.isFinite(score) ? Math.min(max, Math.max(min, Math.round(score))) : fallback;

  if (kept.some((finding) => finding.severity === 'Critical')) {
    return { score: clamp(1, 5, 4), risk: '높음', verdict: '필수 수정 필요' };
  }
  if (kept.length > 0) {
    return {
      score: clamp(6, 8, 7),
      risk: '보통',
      verdict: '수정 후 머지 권장',
    };
  }
  if (incomplete) return { score: null, risk: risk === '높음' ? '높음' : '보통', verdict: null };
  return { score: clamp(9, 10, 9), risk: '낮음', verdict: '머지 가능' };
}

/**
 * 우리가 정한 점수나 판정이 모델과 다르면 모델이 쓴 요약은 통째로 버리고, 구조로 아는 값만으로 새로 쓴다.
 * 문장을 골라 살리지 않는다. 무엇이 바뀌었는지는 변경 파일 표가 보여 준다.
 */
export function reconcileSummary({
  summary,
  judgements,
  kept = [],
  candidates = [],
  incomplete = false,
  reviewedFileCount = 0,
  unseenFileCount = 0,
}) {
  const overruled = judgements.some(({ score, verdict }) => {
    const final = assessReview({ score, kept, incomplete });
    return (
      (Number.isFinite(score) && score !== final.score) || (verdict && verdict !== final.verdict)
    );
  });
  if (!overruled && findRejected(candidates, kept).length === 0) return summary;

  const titles = kept.slice(0, 3).map((finding) => finding.title);
  const rest = kept.length > titles.length ? ` 외 ${kept.length - titles.length}건` : '';
  return [
    `파일 ${reviewedFileCount}개를 검토했습니다.`,
    kept.length > 0
      ? `확정된 지적은 ${kept.length}건입니다: ${titles.join(', ')}${rest}.`
      : '확정된 Critical, Major 지적은 없습니다.',
    ...(unseenFileCount > 0 ? [`검토하지 못한 파일이 ${unseenFileCount}개 있습니다.`] : []),
  ].join(' ');
}

/** 실행이 겹치거나 다시 돌 때 제목 표현만 달라진 같은 지적인지 본다. */
export function isSameFinding(a, b) {
  return (
    a.path === b.path &&
    Math.abs(a.line - b.line) <= DUPLICATE_LINE_DISTANCE &&
    sameTitle(a.title, b.title)
  );
}

/** 묶음끼리 또는 한 응답 안에서 겹친 지적을 하나로 모은다. 더 심각한 쪽을 남긴다. */
export function dedupeFindings(findings) {
  const unique = [];
  for (const finding of findings) {
    const index = unique.findIndex((item) => isSameFinding(item, finding));
    if (index < 0) unique.push(finding);
    else if (finding.severity === 'Critical') unique[index] = finding;
  }
  return unique;
}

/**
 * 모델이 쓴 글에서 멘션이 울리거나 숨은 주석이 생기지 않게 폭 없는 공백을 끼운다.
 * 어디가 코드인지 해석하지 않고 전부 바꾼다. 원문을 지켜야 하는 제안 코드에는 쓰지 않는다.
 */
export function softenText(text) {
  return String(text ?? '')
    .replace(/@(?=[A-Za-z0-9])/g, '@\u200b')
    .replace(/<(?=!--)/g, '<\u200b')
    .replace(/--(?=!?>)/g, '--\u200b');
}
