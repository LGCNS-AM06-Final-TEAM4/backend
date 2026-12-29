"""Card images: reuse, new ones, storage and failures (WBS 3.9.1)."""

import base64
import json
from datetime import UTC, datetime
from time import time
from types import SimpleNamespace
from uuid import UUID

import httpx
import pytest
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session

from app.core.config import Settings
from app.services.card_images import (
    CLAIM_SECONDS,
    KST,
    CardImage,
    CardImages,
    ImageClaim,
    ImageUsage,
    Subject,
    rejected_urls,
    subject_of,
    wished_theme,
)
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


def test_a_rejected_image_leaves_the_cards_that_show_it(cards):
    images = CardImages(settings(), http=servers([]), storage=Storage(), openai=Writer())
    shown, job = cards(images)
    bad = shown[0]["imageUrl"]
    with cards.sessions() as db, db.begin():
        db.query(CardImage).filter_by(s3_key=bad.removeprefix(f"{CDN}/")).one().status = "REJECTED"
        db.query(CardImage).filter_by(
            s3_key=shown[1]["imageUrl"].removeprefix(f"{CDN}/")
        ).one().status = "APPROVED"
    with cards.sessions() as db:
        now = EventRuntime().read(db, job).cards
    now = {card.eventCardId: card for card in now}
    hidden = now[shown[0]["eventCardId"]]
    assert (hidden.imageStatus, hidden.imageUrl) == ("FAILED", None)
    assert (hidden.title, hidden.description) == (shown[0]["title"], shown[0]["description"])
    for card in shown[1:]:
        assert str(now[card["eventCardId"]].imageUrl) == card["imageUrl"]


def test_rejected_urls_compare_the_whole_key(shopping):
    sessions = shopping[1]
    saved(sessions, SOUP, "bad", "REJECTED")
    saved(sessions, SOUP, "good", "UNREVIEWED")
    bad = [f"{CDN}/images/bad.png", "https://old-cdn.test/images/bad.png?v=1"]
    others = [f"{CDN}/images/good.png", f"{CDN}/images/not-bad.png", f"{CDN}/bad.png", None, ""]
    with sessions() as db:
        assert rejected_urls(db, bad + others) == set(bad)
        assert rejected_urls(db, []) == set()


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


def used(sessions, server="gpu", start=None):
    """The images counted today for a server. Sets the number first when one is given."""
    day = datetime.now(KST if server == "gpu" else UTC).date().isoformat()
    with sessions() as db, db.begin():
        if start is not None:
            db.add(ImageUsage(server=server, day=day, used=start))
            db.add(ImageUsage(server=server, day="2026-01-01", used=50))  # not today
        row = db.get(ImageUsage, (server, day))
        return row.used if row else 0


def make(engine, images, job, *subjects):
    EventRuntime.make_images(engine, images, job, {f"{job}{n}": s for n, s in enumerate(subjects)})


def test_the_other_server_is_asked_when_one_fails(cards):
    calls = []
    images = CardImages(
        settings(), http=servers(calls, cloudflare=429), storage=Storage(), openai=Writer()
    )
    shown, _ = cards(images)
    assert {card["imageStatus"] for card in shown} == {"READY"}
    assert sorted(calls) == ["cloudflare"] * 4 + ["gpu"] * 4
    with cards.sessions() as db:
        assert {row.provider for row in db.query(CardImage)} == {"gpu"}
        assert db.query(ImageClaim).count() == 0
    assert used(cards.sessions) == 4


def test_a_card_made_elsewhere_leaves_the_last_gpu_image_to_the_next(shopping):
    sessions, calls = shopping[1], []

    def answer(request):
        body, gpu = json.loads(request.content), request.url.host == "gpu.test"
        calls.append(("gpu" if gpu else "cloudflare", body["prompt"][:8]))
        image = base64.b64encode(PNG).decode()
        if gpu:
            return httpx.Response(200, json={"data": [{"b64_json": image}]})
        first = body["prompt"].startswith("Prompt 0")
        return httpx.Response(200 if first else 429, json={"result": {"image": image}})

    used(sessions, start=49)
    images = CardImages(
        settings(), http=httpx.Client(transport=httpx.MockTransport(answer)), storage=Storage(),
        openai=Writer(),
    )
    make(sessions.kw["bind"], images, "job", SOUP, SOUP._replace(recipe_id="R2"))
    with sessions() as db:
        made = {row.recipe_id: row.provider for row in db.query(CardImage)}
    assert made == {"R1": "cloudflare", "R2": "gpu"}
    assert max(calls) == ("gpu", "Prompt 1")
    assert used(sessions) == 50


def test_the_gpu_server_has_a_daily_limit(cards):
    used(cards.sessions, start=1)
    calls = []
    images = CardImages(
        settings(image_providers="gpu", gpu_daily_limit=3), http=servers(calls),
        storage=Storage(), openai=Writer(),
    )
    shown, _ = cards(images)
    assert calls == ["gpu"] * 2
    assert sorted(card["imageStatus"] for card in shown) == ["FAILED"] * 2 + ["READY"] * 2
    assert used(cards.sessions) == 3


@pytest.mark.parametrize(("error", "counted"), [
    (httpx.ConnectError("down"), 0),
    (httpx.ReadTimeout("slow"), 1),  # the server may have made it
])
def test_a_refused_gpu_image_is_not_counted(shopping, error, counted):
    def answer(request):
        raise error

    sessions = shopping[1]
    images = CardImages(
        settings(image_providers="gpu"), storage=Storage(), openai=Writer(),
        http=httpx.Client(transport=httpx.MockTransport(answer)),
    )
    make(sessions.kw["bind"], images, "job", SOUP)
    assert used(sessions) == counted


def test_an_image_another_request_makes_is_waited_for(cards, monkeypatch):
    calls = []
    images = CardImages(settings(), http=servers(calls), storage=Storage(), openai=Writer())
    subjects = []
    find_images = EventRuntime.find_images

    def claimed_by_another(*args):
        found, missing = find_images(*args)
        subjects.extend(missing.values())
        with cards.sessions() as db, db.begin():
            for subject in subjects:
                assert images.claim(db, subject, "other")
        return found, missing

    def other_finishes(_):  # The first image is saved, and the other request gives up the rest.
        first = subjects.pop(0) if len(subjects) == 4 else None
        if first:
            saved(cards.sessions, first, "made", "UNREVIEWED")
        with cards.sessions() as db, db.begin():
            images.release(db, "other")

    monkeypatch.setattr(EventRuntime, "find_images", staticmethod(claimed_by_another))
    monkeypatch.setattr("app.services.event_runtime.sleep", other_finishes)
    shown, _ = cards(images)
    assert calls == []
    assert [card["imageStatus"] for card in shown] == ["READY"] + ["FAILED"] * 3
    assert shown[0]["imageUrl"] == f"{CDN}/images/made.png"


def test_a_claim_of_a_stopped_server_ends(shopping, monkeypatch):
    images = CardImages(settings())
    with shopping[1]() as db:
        assert images.claim(db, SOUP, "stopped")
        assert not images.claim(db, SOUP, "next")
        later = time() + CLAIM_SECONDS + 1
        monkeypatch.setattr("app.services.card_images.time", lambda: later)
        assert not images.is_claimed(db, SOUP)
        assert images.claim(db, SOUP, "next")


def test_cloudflare_has_a_daily_limit_too(cards):
    calls = []
    images = CardImages(settings(), http=servers(calls), storage=Storage(), openai=Writer())
    assert images.settings.cloudflare_daily_limit == 10
    used(cards.sessions, "cloudflare", start=8)
    shown, _ = cards(images)
    assert {card["imageStatus"] for card in shown} == {"READY"}
    assert sorted(calls) == ["cloudflare"] * 2 + ["gpu"] * 2
    assert used(cards.sessions, "cloudflare") == 10


def failing_saves(monkeypatch, broken):
    """The database refuses the row of an image while broken(image) is true."""
    merge = Session.merge

    def refuse(self, row, **options):
        if broken(row):
            raise OperationalError("INSERT", {}, Exception("database is away"))
        return merge(self, row, **options)

    monkeypatch.setattr(Session, "merge", refuse)
    monkeypatch.setattr("app.services.event_runtime.IMAGE_POLL_SECONDS", 0.01)


def test_an_image_that_was_not_saved_is_saved_again(cards, monkeypatch):
    refused, storage, calls = [], Storage(), []

    def first_two_times(row):
        refused.append(row.s3_key)
        return refused.count(row.s3_key) <= 2 and row.s3_key == refused[0]

    failing_saves(monkeypatch, first_two_times)
    images = CardImages(settings(), http=servers(calls), storage=storage, openai=Writer())
    shown, _ = cards(images)
    assert {card["imageStatus"] for card in shown} == {"READY"}
    assert refused.count(refused[0]) == 3
    assert len(calls) == len(storage.files) == 4  # nothing was made or stored twice
    with cards.sessions() as db:
        assert {row.s3_key for row in db.query(CardImage)} == {f["Key"] for f in storage.files}


def test_an_image_that_cannot_be_saved_does_not_stop_the_others(cards, monkeypatch):
    refused = []

    def always_the_first(row):
        refused.append(row.s3_key)
        return row.s3_key == refused[0]

    failing_saves(monkeypatch, always_the_first)
    monkeypatch.setattr("app.services.event_runtime.CLAIM_SECONDS", 0.5)
    images = CardImages(settings(), http=servers([]), storage=Storage(), openai=Writer())
    shown, _ = cards(images)
    assert sorted(card["imageStatus"] for card in shown) == ["FAILED"] + ["READY"] * 3
    with cards.sessions() as db:
        assert db.query(CardImage).count() == 3
        assert db.query(ImageClaim).count() == 0


def test_a_late_image_is_dropped_when_another_request_took_over(cards, monkeypatch):
    images = CardImages(settings(), storage=Storage(), openai=Writer(), http=servers([]))
    monkeypatch.setattr("app.services.event_runtime.IMAGE_POLL_SECONDS", 0.01)
    release, taken = images.release, []

    def taken_over(db, owner, subject=None):  # The claim ran out and the other one is finished.
        if subject and not taken:
            taken.append(subject)
            db.query(ImageClaim).filter_by(recipe_id=subject.recipe_id, scene=subject.scene).delete()
            db.add(CardImage(
                id="other", recipe_id=subject.recipe_id, scene=subject.scene, theme=subject.theme,
                s3_key="images/other.png", status="UNREVIEWED", provider="gpu", prompt="p",
                created_at=1.0,
            ))
            db.flush()
        return release(db, owner, subject)

    monkeypatch.setattr(images, "release", taken_over)
    shown, _ = cards(images)
    assert {card["imageStatus"] for card in shown} == {"READY"}
    assert f"{CDN}/images/other.png" in {card["imageUrl"] for card in shown}
    with cards.sessions() as db:
        assert db.query(CardImage).filter_by(recipe_id=taken[0].recipe_id).count() == 1
        assert db.query(CardImage).count() == 4


def test_two_cards_with_the_same_image_make_it_once(shopping):
    calls = []
    images = CardImages(settings(), http=servers(calls), storage=Storage(), openai=Writer())
    make(shopping[1].kw["bind"], images, "job", SOUP, SOUP)
    assert calls == ["cloudflare"]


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
