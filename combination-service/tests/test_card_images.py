"""Card images: reuse, new ones, storage and failures (WBS 3.9.1)."""

import base64
import json
from time import time
from types import SimpleNamespace
from uuid import UUID

import httpx
import pytest

from app.core.config import Settings
from app.services.card_images import CardImage, CardImages, Subject, subject_of, wished_theme
from app.services.event_runtime import CardRun, EventRuntime
from tests.test_confirmation import create
from tests.test_event_cards import key
from tests.test_situations import KITCHEN

PNG = b"\x89PNG\r\n\x1a\n" + b"image"
CDN = "https://cdn.test"
SOUP = Subject("R1", "미역국", ("미역",), "HOME_PARTY", "BIRTHDAY", "생일")


def settings(**changes):
    return Settings(_env_file=None, **{
        "db_password": "test", "llm_mode": "live", "openai_api_key": "test-only",
        "cloudflare_account_id": "account", "cloudflare_api_token": "token",
        "gpu_api_key": "gpu-key", "gpu_base_url": "https://gpu.test/v1",
        "s3_image_bucket": "bucket", "s3_expected_bucket_owner": "123456789012",
        "s3_image_public_base_url": CDN, **changes,
    })


class Storage:
    def __init__(self):
        self.files = []

    def put_object(self, **file):
        self.files.append(file)


class Writer:
    """Stands in for OpenAI: one prompt for each item."""

    def __init__(self):
        self.items = []
        self.chat = SimpleNamespace(completions=self)

    def create(self, messages, **_):
        items = json.loads(messages[1]["content"])["items"]
        self.items += items
        content = json.dumps({"prompts": [f"Prompt {n} 한글" for n in range(len(items))]})
        return SimpleNamespace(choices=[SimpleNamespace(message=SimpleNamespace(content=content))])


def servers(calls, cloudflare=200, gpu=200):
    def answer(request):
        name = "gpu" if request.url.host == "gpu.test" else "cloudflare"
        calls.append(name)
        status = gpu if name == "gpu" else cloudflare
        image = base64.b64encode(PNG).decode()
        body = {"data": [{"b64_json": image}]} if name == "gpu" else {"result": {"image": image}}
        return httpx.Response(status, json=body if status == 200 else {})

    return httpx.Client(transport=httpx.MockTransport(answer))


def saved(sessions, subject, name, status, created=1.0, provider="gpu"):
    with sessions() as db, db.begin():
        db.add(CardImage(
            id=name, recipe_id=subject.recipe_id, scene=subject.scene, theme=subject.theme,
            s3_key=f"images/{name}.png", status=status, provider=provider, prompt="p",
            created_at=created,
        ))


@pytest.fixture
def cards(shopping):
    """Confirms a request and makes its cards. Returns the cards the screen gets."""
    c, sessions = shopping
    c.app.state.engine = sessions.kw["bind"]

    def run(images, text="친구 생일파티 네 명"):
        c.app.state.shopping_jobs = EventRuntime(lambda: KITCHEN, lambda: images)
        path = create(c, text)
        body = {"confirm": True, "date": "2027-11-01"}
        assert c.patch(path + "/conditions", json=body).status_code == 200
        path += "/event-cards"
        job = c.post(path, headers=key()).json()["data"]["jobId"]
        return c.get(path).json()["data"]["cards"], job

    run.client, run.sessions = c, sessions
    return run


def test_new_images_are_stored_and_reused(cards):
    storage, writer, calls = Storage(), Writer(), []
    images = CardImages(settings(), http=servers(calls), storage=storage, openai=writer)
    first, _ = cards(images)
    assert len(first) == 4
    assert all(card["imageStatus"] == "READY" for card in first)
    assert {card["imageUrl"] for card in first} == {f"{CDN}/{f['Key']}" for f in storage.files}
    assert calls == ["cloudflare"] * 4
    file = storage.files[0]
    assert file["Key"].startswith("images/combination/dev/") and file["Key"].endswith(".png")
    assert file["ContentType"] == "image/png" and file["ExpectedBucketOwner"] == "123456789012"
    with cards.sessions() as db:
        rows = db.query(CardImage).all()
        assert {row.status for row in rows} == {"UNREVIEWED"}
        assert all(row.prompt.isascii() for row in rows)
    second, _ = cards(images)
    assert [card["imageUrl"] for card in second] == [card["imageUrl"] for card in first]
    assert len(calls) == 4  # nothing new was made


def test_a_wished_theme_changes_only_the_dudu_pick_image(cards):
    writer, calls = Writer(), []
    images = CardImages(settings(), http=servers(calls), storage=Storage(), openai=writer)
    cards(images)
    cards(images, "친구 생일파티 네 명 공룡 테마로")
    assert len(calls) == 5
    assert writer.items[-1]["theme"] == "DINOSAUR"


def test_approved_first_and_never_a_rejected_one(shopping):
    _, sessions = shopping
    images = CardImages(settings())
    saved(sessions, SOUP, "rejected", "REJECTED", 9)
    with sessions() as db:
        assert images.find(db, SOUP) is None
    saved(sessions, SOUP, "old", "UNREVIEWED", 1)
    saved(sessions, SOUP, "new", "UNREVIEWED", 2)
    with sessions() as db:
        assert images.find(db, SOUP) == "images/new.png"
    saved(sessions, SOUP, "approved", "APPROVED", 0)
    with sessions() as db:
        assert images.find(db, SOUP) == "images/approved.png"
        assert images.find(db, SOUP._replace(scene="PICNIC")) is None


def test_the_other_server_is_asked_when_one_fails():
    calls = []
    images = CardImages(settings(), http=servers(calls, cloudflare=429), storage=Storage())
    assert images.make(SOUP, "prompt").provider == "gpu"
    assert calls == ["cloudflare", "gpu"]


def test_the_gpu_server_has_a_daily_limit(cards):
    saved(cards.sessions, SOUP, "yesterday", "UNREVIEWED", 1)
    saved(cards.sessions, SOUP, "today", "REJECTED", time())
    calls = []
    images = CardImages(
        settings(image_providers="gpu", gpu_daily_limit=3), http=servers(calls),
        storage=Storage(), openai=Writer(),
    )
    shown, _ = cards(images)
    assert calls == ["gpu"] * 2
    assert sorted(card["imageStatus"] for card in shown) == ["FAILED"] * 2 + ["READY"] * 2


def test_the_prompt_is_told_the_scene():
    writer = Writer()
    subjects = [
        subject_of("DEFAULT", {"situation": "일상 식사", "place": place}, "", [("R1", "잡채", [])])
        for place in ("HOME", "OFFICE")
    ]
    CardImages(settings(), openai=writer).write_prompts(subjects)
    assert [item["scene"] for item in writer.items] == ["HOME_DINING", "OFFICE_MEAL"]
    assert {item["situation"] for item in writer.items} == {"일상 식사"}


def test_cards_stay_when_no_server_answers(cards):
    images = CardImages(
        settings(), http=servers([], cloudflare=500, gpu=500), storage=Storage(), openai=Writer()
    )
    shown, _ = cards(images)
    assert len(shown) == 4
    assert {(card["imageStatus"], card["imageUrl"]) for card in shown} == {("FAILED", None)}


def test_cards_stay_when_no_prompt_can_be_written(cards):
    shown, _ = cards(CardImages(settings(), storage=Storage(), openai=object()))
    assert {card["imageStatus"] for card in shown} == {"FAILED"}


@pytest.mark.parametrize("missing", [
    {"s3_image_bucket": ""}, {"llm_mode": "mock"},
    {"cloudflare_api_token": "replace-with-cloudflare-api-token", "gpu_api_key": ""},
])
def test_nothing_is_made_without_the_settings(cards, missing):
    shown, _ = cards(CardImages(settings(**missing)))
    assert {card["imageStatus"] for card in shown} == {"FAILED"}


def test_an_image_nobody_makes_any_more_is_not_awaited(cards):
    images = CardImages(settings(), http=servers([]), storage=Storage(), openai=Writer())
    _, job = cards(images)
    with cards.sessions() as db, db.begin():
        run = db.get(CardRun, job)
        run.cards = [{**card, "imageStatus": "PENDING", "imageUrl": None} for card in run.cards]
    with cards.sessions() as db:
        read = cards.client.app.state.shopping_jobs.read
        assert {card.imageStatus for card in read(db, UUID(job)).cards} == {"PENDING"}
        db.get(CardRun, job).deadline = 0
        db.commit()
        assert {card.imageStatus for card in read(db, UUID(job)).cards} == {"FAILED"}


@pytest.mark.parametrize(("text", "theme"), [
    ("공룡 테마로 해줘", "DINOSAUR"), ("우주 컨셉 생일상", "SPACE"), ("하트 모양 도시락", "하트"),
    ("공룡을 좋아하는 아이", "DINOSAUR"), ("바다 좋아해서 바다로 가", "DEFAULT"),
    ("예쁜 모양으로", "DEFAULT"), ("저녁 두 명", "DEFAULT"),
])
def test_the_theme_the_user_asks_for(text, theme):
    assert wished_theme(text) == theme


@pytest.mark.parametrize(("situation", "place", "text", "campaign", "expected"), [
    ("일상 식사", None, "", None, ("HOME_DINING", "DEFAULT")),
    ("일상 식사", "OFFICE", "", None, ("OFFICE_MEAL", "DEFAULT")),
    ("캠핑", None, "글램핑 가", None, ("GLAMPING", "DEFAULT")),
    ("템플스테이", None, "", None, ("템플스테이", "DEFAULT")),  # never a photo of another scene
    ("집들이", None, "", "추석", ("HOME_PARTY", "CHUSEOK")),
])
def test_the_scene_of_a_card(situation, place, text, campaign, expected):
    conditions = {"situation": situation, "place": place}
    found = subject_of("SEASON", conditions, text, [("R1", "잡채", ["당면"])], campaign)
    assert (found.scene, found.theme) == expected
