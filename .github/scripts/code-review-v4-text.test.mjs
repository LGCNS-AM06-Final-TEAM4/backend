// 프론트엔드와 백엔드 저장소가 같은 내용으로 두는 시험이다.
import assert from 'node:assert/strict';
import test from 'node:test';

import { assessReview, isSameFinding, reconcileSummary, softenText } from './review/text.mjs';

const major = (title, line = 1) => ({ severity: 'Major', path: 'a.ts', line, title });

const reconcile = ({ score = 9, verdict = '머지 가능', ...rest }) =>
  reconcileSummary({ judgements: [{ score, verdict }], reviewedFileCount: 3, ...rest });
const REWRITTEN = '파일 3개를 검토했습니다. 확정된 Critical, Major 지적은 없습니다.';

test('우리 판단이 모델과 다르면 요약을 문장으로 고르지 않고 통째로 새로 쓴다', () => {
  const kept = [major('SQL 인젝션', 9)];
  const dropped = major('주문 조회 시 NPE');
  // FE #49의 실제 요약과, 두 차례 검수에서 문장 고르기를 빠져나갔거나 잘못 지워진 문장들
  for (const summary of [
    '온보딩 화면을 구현한 PR입니다. O-02c 직접 입력 요구사항 누락이 확인됩니다.',
    '주문 API를 구현했습니다. 결제 상태가 잘못 변경되었습니다.',
    '결제 로직을 추가했습니다. 기존 인증 검증 로직이 삭제되었습니다.',
    '토큰이나 세션을 검증하는 필터를 추가했습니다.',
  ]) {
    assert.equal(reconcile({ summary, candidates: [dropped] }), REWRITTEN, '지적이 기각됨');
    assert.equal(reconcile({ summary, score: 5 }), REWRITTEN, '낮은 점수를 올림');
    assert.equal(reconcile({ summary, verdict: '필수 수정 필요' }), REWRITTEN, '판정이 바뀜');
  }
  const approved = {
    summary: '치명적 결함이 없으며 바로 머지 가능합니다.',
    kept,
    candidates: kept,
  };
  for (const judgement of [{}, { score: 7 }, { verdict: '수정 후 머지 권장' }]) {
    assert.equal(
      reconcile({ ...approved, ...judgement }),
      '파일 3개를 검토했습니다. 확정된 지적은 1건입니다: SQL 인젝션.',
    );
  }
  assert.equal(
    reconcile({ summary: '문제없습니다.', incomplete: true, unseenFileCount: 2 }),
    `${REWRITTEN} 검토하지 못한 파일이 2개 있습니다.`,
  );
});

test('여러 묶음 가운데 하나라도 최종 판정과 다르게 말했으면 새로 쓴다', () => {
  const kept = [major('SQL 인젝션', 9)];
  const summary = reconcileSummary({
    summary: '바로 머지해도 됩니다. 주문 검색을 추가했습니다.',
    judgements: [
      { score: 9, verdict: '머지 가능' },
      { score: 7, verdict: '수정 후 머지 권장' },
    ],
    kept,
    candidates: kept,
    reviewedFileCount: 5,
  });
  assert.equal(summary, '파일 5개를 검토했습니다. 확정된 지적은 1건입니다: SQL 인젝션.');
});

test('판단이 같으면 실제 요약을 한 글자도 바꾸지 않는다', () => {
  // BE #30, #63, FE #44의 실제 요약
  for (const summary of [
    '문서와 로컬 compose의 Valkey 버전 표기를 운영 ElastiCache와 동일한 8.1로 통일했습니다. 코드·인프라 로직 변경은 없고 이미지 태그와 문서 표기만 정리되었습니다.',
    'Gateway/Identity/Order의 환경변수 전달 범위와 README 안내를 갱신한 PR입니다. 보안 비밀값 노출은 없고 포트 바인딩·fail-fast 구조도 유지됩니다.',
    '구조와 상태 경계는 깔끔하며, 안전 영역 inset·스크린리더 라벨 등 소소한 개선 항목만 있습니다.',
  ]) {
    assert.equal(reconcile({ summary }), summary);
    const kept = [major('SQL 인젝션', 9)];
    const agreed = { score: 7, verdict: '수정 후 머지 권장', kept, candidates: kept };
    assert.equal(reconcile({ summary, ...agreed }), summary);
  }
});

test('점수와 판정은 확정된 지적을 따르고, 다 보지 못했으면 머지 가능이라고 하지 않는다', () => {
  const critical = { ...major('x'), severity: 'Critical' };
  assert.deepEqual(assessReview({ score: 9, risk: '낮음', kept: [critical] }), {
    score: 5,
    risk: '높음',
    verdict: '필수 수정 필요',
  });
  assert.deepEqual(assessReview({ score: 9, risk: '낮음', kept: [major('x')] }), {
    score: 8,
    risk: '보통',
    verdict: '수정 후 머지 권장',
  });
  assert.equal(assessReview({ score: 4, risk: '높음' }).verdict, '머지 가능');
  assert.deepEqual(assessReview({ score: 9, risk: '낮음', incomplete: true }), {
    score: null,
    risk: '보통',
    verdict: null,
  });
});

test('모델 글의 @이름과 주석 기호는 어디에 있든 모두 무력해진다', () => {
  for (const text of [
    '@org/team 담당@user a@b.com',
    '`@Transactional` \\`@user\\` `열린 @user',
    '<!--\n\n```\n-->\n@org/team',
    '- 항목\n    ```java\n    @Transactional\n    ```',
    '<!-- yorijori-unseen a.ts --> <!--> --!>',
  ]) {
    const soft = softenText(text);
    assert.doesNotMatch(soft, /@[A-Za-z0-9]|<!--|--!?>/);
    assert.equal(soft.replaceAll('\u200b', ''), text, '보이는 글자는 그대로다');
    assert.equal(softenText(soft), soft);
  }
});

test('제목 표현만 다른 같은 지적은 중복으로 보고, 다른 지적은 살린다', () => {
  const at = (title, line = 12, path = 'a.ts') => ({ path, line, title });
  assert.ok(
    isSameFinding(at('X-User-Id 헤더 검증 누락'), at('X-User-Id 헤더를 검증하지 않음', 13)),
  );
  assert.ok(!isSameFinding(at('X-User-Id 헤더 검증 누락'), at('X-User-Id 헤더 검증 누락', 40)));
  assert.ok(!isSameFinding(at('타임아웃 누락'), at('재시도 누락')));
});
