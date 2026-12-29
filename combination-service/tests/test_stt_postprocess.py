import asyncio
import json
from types import SimpleNamespace

import httpx
import pytest
from openai import APITimeoutError, InternalServerError, RateLimitError

from app.core.config import Settings
from app.services import stt_postprocess
from app.services.stt_postprocess import (
    VOICE_POSTPROCESS_SYSTEM_PROMPT,
    postprocess_transcript,
    validate_postprocessed_text,
)


def _settings(**overrides) -> Settings:
    defaults = {
        "_env_file": None,
        "db_password": "test",
        "llm_mode": "live",
        "openai_api_key": "sk-test-valid-key",
        "stt_postprocess_enabled": True,
        "stt_postprocess_timeout_seconds": 3.5,
    }
    defaults.update(overrides)
    return Settings(**defaults)


def test_system_prompt_protects_exclusions_and_key_conditions() -> None:
    assert "김밥 말고" in VOICE_POSTPROCESS_SYSTEM_PROMPT
    assert "있어" in VOICE_POSTPROCESS_SYSTEM_PROMPT
    assert "없어" in VOICE_POSTPROCESS_SYSTEM_PROMPT
    assert "빼줘" in VOICE_POSTPROCESS_SYSTEM_PROMPT


@pytest.mark.parametrize(
    "raw_variant",
    [
        "한 명이 땅콩 알레르지 있대",
        "한 명이 땅콩 알러지 있대",
        "한 명이 땅콩 알러기 있대",
        "한 명이 땅콩 알로지 있대",
    ],
)
def test_guardrail_allows_allergy_typo_variants(raw_variant: str) -> None:
    ok, reason = validate_postprocessed_text(raw_variant, "한 명이 땅콩 알레르기 있대")
    assert (ok, reason) == (True, None)


def test_guardrail_allows_simple_notation_and_phonetic_fixes() -> None:
    assert validate_postprocessed_text("넷이서 장볼게", "4명 장볼게") == (True, None)
    assert validate_postprocessed_text("삼만원으로 장볼게", "3만원으로 장볼게") == (True, None)
    assert validate_postprocessed_text("오이 배줘", "오이 빼줘") == (True, None)
    assert validate_postprocessed_text("고수도 배 줘", "고수도 빼줘") == (True, None)
    assert validate_postprocessed_text("개 알러지 빼줘", "게 알레르기 빼줘") == (True, None)
    assert validate_postprocessed_text("오지만 빼줘", "오징어만 빼줘") == (True, None)
    assert validate_postprocessed_text("밀폐유나베 말고 감바스", "밀푀유나베 말고 감바스") == (
        True,
        None,
    )
    assert validate_postprocessed_text(
        "캠핑 사민분 밀폐유나베 땅콩 알레르지",
        "캠핑 3인분 밀푀유나베 땅콩 알레르기",
    ) == (True, None)
    assert validate_postprocessed_text(
        "어 집들이 하는데 어 네 명이고 어 5만원으로 어 밀폐유나베 만들고 싶어",
        "집들이 하는데 4명이고 5만원으로 밀푀유나베 만들고 싶어",
    ) == (True, None)
    assert validate_postprocessed_text("성인 두 명 아이 세 명", "성인 2명 아이 3명") == (True, None)
    assert validate_postprocessed_text("예산 삼만 원 이하로", "예산 3만원 이하로") == (True, None)
    assert validate_postprocessed_text("새우 못먹어요", "새우 못 먹어요") == (True, None)
    assert validate_postprocessed_text("새우 안넣어줘", "새우 안 넣어줘") == (True, None)
    assert validate_postprocessed_text("예산 삼만 오백원", "예산 3만 500원") == (True, None)
    assert validate_postprocessed_text("예산 삼만 오백원", "예산 30,500원") == (True, None)
    assert validate_postprocessed_text("예산 삼만 이천오백원", "예산 32,500원") == (True, None)
    assert validate_postprocessed_text("예산 만 오백원", "예산 10,500원") == (True, None)
    assert validate_postprocessed_text("예산 오천 오백원", "예산 5,500원") == (True, None)
    assert validate_postprocessed_text("어른 둘 아이 셋", "어른 2명 아이 3명") == (True, None)
    assert validate_postprocessed_text("어른 두 분 아이 세 분", "어른 2분 아이 3분") == (True, None)
    assert validate_postprocessed_text("양파 두 개 당근 세 개", "양파 2개 당근 3개") == (True, None)
    assert validate_postprocessed_text("집들이 인원 넷", "집들이 인원 4명") == (True, None)
    assert validate_postprocessed_text("예산 한 삼만원 정도로", "예산 한 3만원 정도로") == (
        True,
        None,
    )
    assert validate_postprocessed_text("이십 명 장볼게", "20명 장볼게") == (True, None)
    assert validate_postprocessed_text("삼십 명 장볼게", "30명 장볼게") == (True, None)
    assert validate_postprocessed_text("스무 명 장볼게", "20명 장볼게") == (True, None)
    assert validate_postprocessed_text("서른 명 장볼게", "30명 장볼게") == (True, None)
    assert validate_postprocessed_text("십오 명 장볼게", "15명 장볼게") == (True, None)


def test_guardrail_allows_explicit_scoped_self_corrections() -> None:
    assert validate_postprocessed_text("세 명 아니 네 명", "4명") == (True, None)
    assert validate_postprocessed_text("세 명 아니 네 명", "네 명") == (True, None)
    assert validate_postprocessed_text("3만원 아니 4만원", "4만원") == (True, None)
    assert validate_postprocessed_text("삼만원 말고 오만원", "5만원") == (True, None)
    assert validate_postprocessed_text(
        "새우 알러지 아 새우는 괜찮고 게 알러지",
        "게 알레르기",
    ) == (True, None)
    assert validate_postprocessed_text(
        "집들이 네 명이고 새우 알러지 아 새우는 괜찮고 게 알러지 있어",
        "집들이 4명이고 게 알레르기 있어",
    ) == (True, None)
    assert validate_postprocessed_text("어른 둘 아니 셋", "어른 셋") == (True, None)
    assert validate_postprocessed_text("어른 둘 아니 셋", "어른 3명") == (True, None)
    assert validate_postprocessed_text("양파 두 개 아니 세 개", "양파 세 개") == (True, None)
    assert validate_postprocessed_text("양파 두 개 아니 세 개", "양파 3개") == (True, None)


def test_guardrail_rejects_unrelated_malgo_exempting_allergen_drop() -> None:
    raw = "땅콩 알레르기 있어 간식 말고 저녁으로"
    assert validate_postprocessed_text(raw, "알레르기 있어 간식 말고 저녁으로") == (
        False,
        "dropped_allergen",
    )
    assert validate_postprocessed_text(raw, "땅콩 있어 간식 말고 저녁으로") == (
        False,
        "dropped_allergen",
    )
    assert validate_postprocessed_text(raw, "간식 말고 저녁으로") == (
        False,
        "dropped_allergen",
    )
    assert validate_postprocessed_text(raw, "땅콩 알레르기 있어 간식 말고 저녁으로") == (True, None)


def test_guardrail_rejects_exclusion_and_contrast_deletion_or_mutation() -> None:
    assert validate_postprocessed_text("김밥 말고 샌드위치", "샌드위치") == (
        False,
        "exclusion_changed",
    )
    assert validate_postprocessed_text("김밥 말고 샌드위치", "라면 말고 샌드위치") == (
        False,
        "exclusion_changed",
    )
    assert validate_postprocessed_text("김밥 말고 샌드위치", "김밥 말고 샌드위치") == (True, None)
    assert validate_postprocessed_text("오이 빼줘", "오이") == (False, "exclusion_changed")
    assert validate_postprocessed_text("고수 빼고 만들어줘", "고수 만들어줘") == (
        False,
        "exclusion_changed",
    )
    assert validate_postprocessed_text("땅콩 제외해줘", "땅콩 해줘") == (False, "exclusion_changed")


@pytest.mark.parametrize(
    ("raw", "candidate"),
    [
        ("견과류 피해주세요", "견과류 주세요"),
        ("견과류 주세요", "견과류 피해주세요"),
        ("오이는 피할래", "오이는 할래"),
        ("오이 피해주고 양파 주세요", "오이 주고 양파 주세요"),
    ],
)
def test_guardrail_keeps_avoid_requests(raw: str, candidate: str) -> None:
    assert validate_postprocessed_text(raw, candidate) == (False, "exclusion_changed")


def test_guardrail_allows_spacing_of_avoid_request() -> None:
    assert validate_postprocessed_text("견과류 피해주세요", "견과류 피해 주세요") == (True, None)


def test_guardrail_rejects_headcount_budget_and_polarity_changes() -> None:
    assert validate_postprocessed_text("집들이 4명 장볼게", "집들이 2명 장볼게") == (
        False,
        "headcount_changed",
    )
    assert validate_postprocessed_text("집들이 4명 장볼게", "집들이 장볼게") == (
        False,
        "headcount_changed",
    )
    assert validate_postprocessed_text("3만원으로 장볼게", "4만원으로 장볼게") == (
        False,
        "budget_changed",
    )
    assert validate_postprocessed_text("3만원으로 장볼게", "장볼게") == (
        False,
        "budget_changed",
    )
    assert validate_postprocessed_text("집에 계란 있어", "집에 계란 없어") == (
        False,
        "polarity_changed",
    )
    assert validate_postprocessed_text("집에 계란 없어", "집에 계란 있어") == (
        False,
        "polarity_changed",
    )
    assert validate_postprocessed_text("집에 계란 있어", "집에 계란") == (
        False,
        "polarity_changed",
    )


@pytest.mark.parametrize(
    "case_name,raw_text,mutated_text,expected_reason",
    [
        (
            "allergen_polarity_swap",
            "새우 알레르기 있고 우유 알레르기 없어",
            "새우 알레르기 없고 우유 알레르기 있어",
            "allergen_polarity_changed",
        ),
        (
            "allergen_negation_flip",
            "새우 알레르기 아니야",
            "새우 알레르기야",
            "allergen_polarity_changed",
        ),
        (
            "non_dict_allergen_target_dropped",
            "키위 알레르기 있어",
            "알레르기 있어",
            "dropped_allergen",
        ),
        (
            "possession_target_polarity_swap",
            "양파는 있고 당근은 없어",
            "당근은 있고 양파는 없어",
            "polarity_changed",
        ),
        (
            "allergen_named_malgo_deleted",
            "새우 말고 오징어 주세요",
            "오징어 주세요",
            "dropped_allergen",
        ),
        (
            "headcount_modifier_count_swap",
            "성인 2명 아이 3명",
            "성인 3명 아이 2명",
            "headcount_changed",
        ),
        (
            "headcount_modifier_order_swap",
            "성인 2명 아이 3명",
            "아이 2명 성인 3명",
            "headcount_changed",
        ),
        (
            "budget_with_bakke_suffix_mutated",
            "예산 3만원밖에 없어",
            "예산 5만원밖에 없어",
            "budget_changed",
        ),
        (
            "budget_qualifier_iha_to_isang",
            "3만원 이하",
            "3만원 이상",
            "budget_changed",
        ),
        (
            "budget_qualifier_miman_to_chogwa",
            "3만원 미만",
            "3만원 초과",
            "budget_changed",
        ),
        (
            "budget_qualifier_inae_to_isang",
            "3만원 이내",
            "3만원 이상",
            "budget_changed",
        ),
        (
            "gimbap_malgo_deleted",
            "김밥 말고 샌드위치",
            "샌드위치",
            "exclusion_changed",
        ),
        (
            "allergen_dropped_with_unrelated_malgo",
            "땅콩 알레르기 있어 간식 말고 저녁으로",
            "간식 말고 저녁으로",
            "dropped_allergen",
        ),
        (
            "fail_closed_dish_substitution",
            "집들이 4명 김치찌개 만들어줘",
            "집들이 4명 파스타 만들어줘",
            "content_changed",
        ),
        (
            "fail_closed_content_order_swap",
            "김치찌개는 매운 거 말고 순한 거",
            "김치찌개는 순한 거 말고 매운 거",
            "content_order_changed",
        ),
        (
            "negation_mot_spaced_dropped",
            "새우 못 먹어요",
            "새우 먹어요",
            "negation_changed",
        ),
        (
            "negation_an_spaced_dropped",
            "새우 안 넣어줘",
            "새우 넣어줘",
            "negation_changed",
        ),
        (
            "negation_mot_attached_dropped",
            "새우 못먹어요",
            "새우 먹어요",
            "negation_changed",
        ),
        (
            "negation_an_attached_dropped",
            "새우 안넣어줘",
            "새우 넣어줘",
            "negation_changed",
        ),
        (
            "negation_jima_dropped",
            "새우 넣지 마",
            "새우 넣어",
            "negation_changed",
        ),
        (
            "bare_number_order_swap",
            "어른 2 아이 3",
            "어른 3 아이 2",
            "number_changed",
        ),
        (
            "bare_number_dropped",
            "인원 4",
            "인원",
            "number_changed",
        ),
        (
            "compound_korean_budget_mutated",
            "예산 삼만 오백원",
            "예산 사만 오백원",
            "budget_changed",
        ),
        (
            "korean_standalone_numeral_swap",
            "어른 둘 아이 셋",
            "어른 셋 아이 둘",
            "headcount_changed",
        ),
        (
            "honorific_bun_headcount_swap",
            "어른 두 분 아이 세 분",
            "어른 세 분 아이 두 분",
            "headcount_changed",
        ),
        (
            "korean_standalone_numeral_dropped",
            "집들이 인원 넷",
            "집들이 인원",
            "headcount_changed",
        ),
        (
            "korean_standalone_numeral_partial_dropped",
            "성인 둘 아이 셋",
            "성인 아이 셋",
            "headcount_changed",
        ),
        (
            "classifier_gae_quantity_swap",
            "양파 두 개 당근 세 개",
            "양파 세 개 당근 두 개",
            "number_changed",
        ),
        (
            "fruit_bae_not_miscorrected_to_exclude",
            "사과랑 배 주세요",
            "사과랑 빼주세요",
            "exclusion_changed",
        ),
        (
            "two_digit_sino_headcount_value_changed",
            "이십 명 장볼게",
            "30명 장볼게",
            "headcount_changed",
        ),
    ],
)
def test_guardrail_blocks_all_review_nogo_reproduction_cases(
    case_name: str, raw_text: str, mutated_text: str, expected_reason: str
) -> None:
    ok, reason = validate_postprocessed_text(raw_text, mutated_text)
    assert ok is False, case_name
    assert reason == expected_reason, (case_name, reason)


def test_guardrail_rejects_hallucination_drop_and_length_violations() -> None:
    assert validate_postprocessed_text(
        "집들이 4명 5만원으로 장볼게",
        "집들이 4명 5만원으로 장볼게 땅콩 알레르기 제외",
    ) == (False, "hallucinated_allergen")
    assert validate_postprocessed_text(
        "집들이 4명 5만원으로 장볼게",
        "집들이 4명 5만원으로 장볼게 새우 빼줘",
    ) == (False, "hallucinated_allergen")
    assert validate_postprocessed_text(
        "집들이 4명이고 땅콩 알레르기 있어",
        "집들이 4명이고 있어",
    ) == (False, "dropped_allergen")
    assert validate_postprocessed_text(
        "집들이 4명",
        "집들이 4명 " + "정말 맛있게 준비하고 싶습니다 " * 5,
    ) == (False, "length_out_of_bounds")
    assert validate_postprocessed_text(
        "집들이 4명 5만원으로 밀푀유나베랑 감바스 해먹을 거야",
        "집들이",
    ) == (False, "length_out_of_bounds")
    assert validate_postprocessed_text("집들이 4명", "   ") == (False, "empty_output")


def test_guardrail_handles_comma_slash_and_particle_short_allergens() -> None:
    assert validate_postprocessed_text("새우,게 알러지 빼줘", "새우,게 알레르기 빼줘") == (True, None)
    assert validate_postprocessed_text("새우/개 빼줘", "새우/게 빼줘") == (True, None)
    assert validate_postprocessed_text("게만 빼줘", "게만 빼줘") == (True, None)
    assert validate_postprocessed_text("새우,게 알레르기", "새우 알레르기") == (
        False,
        "dropped_allergen",
    )


@pytest.mark.asyncio
async def test_postprocess_gpt5_uses_reasoning_effort_none_and_max_retries_zero(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    init_captured: list[dict] = []
    captured: list[dict] = []

    class _FakeClient:
        def __init__(self, **kwargs):
            init_captured.append(kwargs)
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _create(self, **kwargs):
            captured.append(kwargs)
            payload = json.dumps(
                {
                    "corrected_text": "한 명이 땅콩 알레르기 있대",
                    "changes": [
                        {"source": "알레르지", "target": "알레르기", "reason": "STT 발음 오인식"}
                    ],
                    "needs_retry": False,
                },
                ensure_ascii=False,
            )
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content=payload))]
            )

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FakeClient)
    res = await postprocess_transcript("한 명이 땅콩 알레르지 있대", _settings())

    assert res.status == "APPLIED"
    assert res.corrected_text == "한 명이 땅콩 알레르기 있대"
    assert len(init_captured) == 1
    assert init_captured[0]["max_retries"] == 0
    assert init_captured[0]["timeout"] == 3.5
    assert len(captured) == 1
    assert captured[0]["model"] == "gpt-5.4-mini"
    assert captured[0]["reasoning_effort"] == "none"
    assert "temperature" not in captured[0]
    assert captured[0]["max_completion_tokens"] == 512
    assert captured[0]["response_format"] == {"type": "json_object"}
    assert captured[0]["timeout"] == 3.5


@pytest.mark.asyncio
async def test_postprocess_non_gpt5_uses_temperature_zero_without_reasoning_effort(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured: list[dict] = []

    class _FakeClient:
        def __init__(self, **kwargs):
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _create(self, **kwargs):
            captured.append(kwargs)
            payload = '```json\n{"corrected_text": "집들이 4명 밀푀유나베", "changes": [], "needs_retry": false}\n```'
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content=payload))]
            )

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FakeClient)
    cfg = _settings(openai_stt_postprocess_model="gpt-4o-mini")
    res = await postprocess_transcript("집들이 네명 밀폐유나베", cfg)

    assert res.status == "APPLIED"
    assert res.corrected_text == "집들이 4명 밀푀유나베"
    assert captured[0]["model"] == "gpt-4o-mini"
    assert captured[0]["temperature"] == 0.0
    assert "reasoning_effort" not in captured[0]


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "error_kind",
    ["timeout_api", "timeout_sleep", "rate_limit_429", "server_500", "bad_json", "non_dict_json"],
)
async def test_postprocess_fallbacks_safely_on_errors(
    monkeypatch: pytest.MonkeyPatch, error_kind: str
) -> None:
    req = httpx.Request("POST", "https://api.openai.com/v1/chat/completions")

    class _FakeClient:
        def __init__(self, **kwargs):
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _create(self, **kwargs):
            if error_kind == "timeout_api":
                raise APITimeoutError(request=req)
            if error_kind == "timeout_sleep":
                await asyncio.sleep(0.5)
                return None
            if error_kind == "rate_limit_429":
                resp = httpx.Response(429, request=req)
                raise RateLimitError("rate limited", response=resp, body=None)
            if error_kind == "server_500":
                resp = httpx.Response(500, request=req)
                raise InternalServerError("server error", response=resp, body=None)
            if error_kind == "bad_json":
                return SimpleNamespace(
                    choices=[SimpleNamespace(message=SimpleNamespace(content="not-json"))]
                )
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content='["array"]'))]
            )

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FakeClient)
    raw = "집들이 네 명 밀폐유나베"
    res = await postprocess_transcript(raw, _settings(stt_postprocess_timeout_seconds=0.05))
    assert res.status == "FALLBACK"
    assert res.corrected_text == raw


@pytest.mark.asyncio
@pytest.mark.parametrize("api_key", ["sk-populated-live-key", ""])
async def test_postprocess_blocks_external_call_when_llm_mode_is_mock(
    monkeypatch: pytest.MonkeyPatch, api_key: str
) -> None:
    called = False

    class _ShouldNotCall:
        def __init__(self, **kwargs):
            nonlocal called
            called = True

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _ShouldNotCall)
    cfg = Settings(
        _env_file=None,
        db_password="test",
        llm_mode="mock",
        openai_api_key=api_key,
        stt_postprocess_enabled=True,
    )
    res = await postprocess_transcript("원문 텍스트", cfg)
    assert res.status == "FALLBACK"
    assert res.reason == "llm_mode_mock"
    assert res.corrected_text == "원문 텍스트"
    assert called is False


@pytest.mark.asyncio
async def test_postprocess_skips_when_disabled_or_missing_key(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    called = False

    class _ShouldNotCall:
        def __init__(self, **kwargs):
            nonlocal called
            called = True

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _ShouldNotCall)

    disabled = await postprocess_transcript("원문 텍스트", _settings(stt_postprocess_enabled=False))
    assert disabled.status == "DISABLED"
    assert disabled.corrected_text == "원문 텍스트"

    missing = await postprocess_transcript(
        "원문 텍스트",
        SimpleNamespace(
            llm_mode="live",
            openai_api_key="",
            stt_postprocess_enabled=True,
            resolved_stt_postprocess_model="gpt-5.4-mini",
            stt_postprocess_timeout_seconds=3.5,
        ),
    )
    assert missing.status == "FALLBACK"
    assert missing.reason == "missing_openai_api_key"
    assert missing.corrected_text == "원문 텍스트"

    placeholder = await postprocess_transcript(
        "원문 텍스트",
        SimpleNamespace(
            llm_mode="live",
            openai_api_key="replace-with-local-openai-key",
            stt_postprocess_enabled=True,
            resolved_stt_postprocess_model="gpt-5.4-mini",
            stt_postprocess_timeout_seconds=3.5,
        ),
    )
    assert placeholder.status == "FALLBACK"
    assert placeholder.corrected_text == "원문 텍스트"
    assert called is False


@pytest.mark.asyncio
@pytest.mark.parametrize(
    "bad_corrected_text",
    [None, 123, ["집들이 4명"], {"text": "집들이 4명"}, True],
)
async def test_postprocess_rejects_non_string_corrected_text(
    monkeypatch: pytest.MonkeyPatch, bad_corrected_text: object
) -> None:
    class _FakeClient:
        def __init__(self, **kwargs):
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _create(self, **kwargs):
            payload = json.dumps(
                {"corrected_text": bad_corrected_text, "changes": [], "needs_retry": False},
                ensure_ascii=False,
            )
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content=payload))]
            )

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FakeClient)
    raw = "집들이 네 명 밀폐유나베"
    res = await postprocess_transcript(raw, _settings())
    assert res.status == "FALLBACK"
    assert res.reason == "invalid_response"
    assert res.corrected_text == raw


@pytest.mark.asyncio
async def test_postprocess_timeout_override_exhausted_skips_call_and_clamps_budget(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    captured: list[dict] = []

    class _FakeClient:
        def __init__(self, **kwargs):
            self.chat = SimpleNamespace(completions=SimpleNamespace(create=self._create))

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def _create(self, **kwargs):
            captured.append(kwargs)
            payload = json.dumps(
                {"corrected_text": "집들이 4명", "changes": [], "needs_retry": False},
                ensure_ascii=False,
            )
            return SimpleNamespace(
                choices=[SimpleNamespace(message=SimpleNamespace(content=payload))]
            )

    monkeypatch.setattr(stt_postprocess, "AsyncOpenAI", _FakeClient)

    exhausted = await postprocess_transcript(
        "집들이 네 명", _settings(), timeout_seconds_override=0.0
    )
    assert exhausted.status == "FALLBACK"
    assert exhausted.reason == "budget_exhausted"
    assert exhausted.corrected_text == "집들이 네 명"
    assert captured == []

    clamped = await postprocess_transcript(
        "집들이 네 명", _settings(stt_postprocess_timeout_seconds=3.5), timeout_seconds_override=1.2
    )
    assert clamped.status == "APPLIED"
    assert clamped.corrected_text == "집들이 4명"
    assert captured[0]["timeout"] == 1.2
