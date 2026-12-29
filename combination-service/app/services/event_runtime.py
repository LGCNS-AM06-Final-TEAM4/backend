"""Request-scoped EVENT_CARDS persistence. No polling or separate queue."""

import logging
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import asdict
from datetime import date, datetime, timedelta, timezone
from time import time
from uuid import UUID, uuid4

from sqlalchemy import JSON, Double, ForeignKey, String, update
from sqlalchemy.orm import Mapped, Session, mapped_column

from app.core.database import Base
from app.models.shopping import Shopping
from app.services.card_images import subject_of
from app.services.card_jobs import TYPES, Card, Job, Snapshot
from app.services.job_completion import publish_if_running
from app.services.situations import campaign_near


class CardRun(Base):
    __tablename__ = "ai_event_card_run"
    id: Mapped[str] = mapped_column(String(36), primary_key=True)
    request_id: Mapped[str] = mapped_column(
        ForeignKey("ai_shopping_request.id", ondelete="CASCADE"), index=True
    )
    owner: Mapped[str] = mapped_column(String(128))
    snapshot: Mapped[dict] = mapped_column(JSON)
    status: Mapped[str] = mapped_column(String(16))
    deadline: Mapped[float] = mapped_column(Double)
    cards: Mapped[list] = mapped_column(JSON)


def cooking_day(conditions) -> date:
    if conditions.get("date"):
        return date.fromisoformat(conditions["date"])
    return datetime.now(timezone(timedelta(hours=9))).date()


def generate_cards(snapshot: Snapshot, campaign: tuple[str, date] | None = None) -> tuple[Card, ...]:
    c = snapshot.conditions
    day = cooking_day(c)
    season, theme = (
        ("겨울", "따뜻한 국물 중심"),
        ("봄", "산뜻한 제철 채소 중심"),
        ("여름", "불 사용을 줄인 시원한"),
        ("가을", "수확철 재료 중심"),
    )[day.month % 12 // 3]
    occasion = c["situation"]
    servings = f"{c['headcount']}인분"
    dishes = ", ".join(c["dishes"][:2]) or occasion
    budget = c["budget"]["amountKrw"]
    time_limit = {"WITHIN_30M": "30분 이내", "WITHIN_1H": "1시간 이내"}.get(c["cookingTime"])
    preferences = [x for x in (time_limit, f"{budget:,}원 이내" if budget else None) if x]
    if c["excludes"] or c["allergens"]:
        preferences.append("제외 재료와 알레르기 조건 반영 요청")
    focus = " · ".join(preferences) or f"{servings}에 맞춘 분량"
    style = "바로 차리는" if snapshot.cook_mode == "PREPARED" else "함께 만드는"
    concepts = (
        (f"{style} {occasion}", f"{dishes} 중심으로 나눠 먹는 {servings} 한 상"),
        (
            (f"{campaign[0]} 기획전", f"{campaign[1].month}월 {campaign[1].day}일 {campaign[0]}에 어울리는 {servings} 구성")
            if campaign else (f"{season} {occasion}", f"{theme} {servings} 구성")
        ),
        (f"나에게 맞춘 {dishes}", focus),
        (f"{occasion} 기본 한 상", f"{servings} 메인과 곁들임을 간단하게"),
    )
    return tuple(
        Card(
            eventCardId=str(uuid4()),
            type=kind,
            title=title,
            description=description,
            imageUrl=None,
            imageStatus="FAILED",
            campaign=campaign and campaign[0],
        )
        for kind, (title, description) in zip(TYPES, concepts, strict=True)
    )


def with_menus(cards, menu_of):
    """Say which dish a card leads to, with one card for each dish.

    Strict conditions can leave fewer than four dishes, or none. Only as many cards are shown, not
    the same dish again and never a card that leads nowhere.
    """
    dishes = {}
    for card in cards:
        if menu := menu_of(card.type):
            dishes.setdefault(menu, card)
    return tuple(
        card.model_copy(update={"title": f"{card.title} · {menu}"})
        for menu, card in dishes.items()
    )


def with_image(card, status, url=None):
    return Card.model_validate({**card.stored(), "imageStatus": status, "imageUrl": url})


class EventRuntime:
    def __init__(self, recipes=lambda: None, images=lambda: None):
        self.recipes = recipes  # Read when cards are made, so startup needs no recipe data.
        self.images = images

    def start_cards(self, db, snapshot, key):
        job_id = uuid4()
        db.add(
            CardRun(
                id=str(job_id),
                request_id=snapshot.request_id,
                owner=snapshot.owner,
                snapshot=asdict(snapshot),
                status="RUNNING",
                deadline=time() + 120,
                cards=[],
            )
        )
        return job_id

    def read(self, db, job_id):
        run = db.get(CardRun, str(job_id), populate_existing=True)
        if not run:
            return None
        row = db.get(Shopping, run.request_id)
        if not row or row.expires <= time():
            return None
        status = run.status
        if status == "RUNNING" and run.deadline <= time():
            status = "FAILED"
        return Job(
            job_id,
            Snapshot(**run.snapshot),
            status,
            cards=tuple(
                # A server that stopped halfway leaves images nobody is making any more.
                with_image(card, "FAILED")
                if card.imageStatus == "PENDING" and run.deadline <= time() else card
                for card in map(Card.model_validate, run.cards)
            ),
        )

    def transition(self, db, job_id, owner, status):
        return (
            db.execute(
                update(CardRun)
                .where(
                    CardRun.id == str(job_id),
                    CardRun.owner == owner,
                    CardRun.status == "RUNNING",
                    CardRun.deadline > time(),
                )
                .values(status=status)
            ).rowcount
            == 1
        )

    def execute(self, engine, job_id: UUID, snapshot: Snapshot):
        try:
            # Without recipe data, and for ready meals until WBS 3.4.7, the text stays general.
            menu = getattr(self.recipes(), "menu", None) if snapshot.cook_mode == "COOK" else None
            asked = (snapshot.conditions, snapshot.cook_mode)
            campaign = campaign_near(cooking_day(snapshot.conditions)) if menu else None
            if campaign and not menu("SEASON", *asked, campaign[0]):
                campaign = None  # No dish of that day fits the conditions or the situation.
            cards = generate_cards(snapshot, campaign)
            if menu:
                cards = with_menus(
                    cards, lambda kind: menu(kind, *asked, *([campaign[0]] if campaign else []))
                )
            images, missing = self.images(), {}
            dishes = getattr(self.recipes(), "dishes", None) if menu else None
            if images and images.can_show and dishes:
                cards, missing = self.find_images(engine, images, cards, snapshot, dishes)
            with Session(engine) as db, db.begin():
                row = db.get(Shopping, snapshot.request_id, with_for_update=True)
                if (
                    not row
                    or row.owner != snapshot.owner
                    or row.expires <= time()
                    or row.revision != snapshot.revision
                    or row.payload["status"] != "CONFIRMED"
                    or row.payload.get("_cardJob") != str(job_id)
                ):
                    self.transition(db, job_id, snapshot.owner, "FAILED")
                    return

                def save_cards(session):
                    run = session.get(CardRun, str(job_id))
                    run.cards = [c.stored() for c in cards]

                published = publish_if_running(db, self, job_id, snapshot.owner, save_cards)
        except Exception:  # noqa: BLE001
            logging.getLogger(__name__).error("Event card generation failed for %s", job_id)
            with Session(engine) as db, db.begin():
                self.transition(db, job_id, snapshot.owner, "FAILED")
            return
        if published and missing:  # The cards are on the screen already. Their images follow.
            self.make_images(engine, images, job_id, missing)

    @staticmethod
    def find_images(engine, images, cards, snapshot, dishes):
        """Cards with the images there are, and the subjects of the images still to be made."""
        found, missing = [], {}
        with Session(engine) as db:
            for card in cards:
                extra = [card.campaign] if card.campaign else []
                recipes = dishes(card.type, snapshot.conditions, snapshot.cook_mode, *extra)
                subject = subject_of(
                    card.type, snapshot.conditions, snapshot.utterance, recipes, card.campaign
                )
                if key := images.find(db, subject):
                    card = with_image(card, "READY", images.url(key))
                elif images.can_make:
                    card = with_image(card, "PENDING")
                    missing[card.eventCardId] = subject
                found.append(card)
        return tuple(found), missing

    @staticmethod
    def make_images(engine, images, job_id, missing):
        """Fill the images in one by one, so the first does not wait for the last."""

        def show(card_id, status, url=None, image=None):
            with Session(engine) as db, db.begin():
                if image:
                    db.add(image)
                # The request may be gone by now.
                if run := db.get(CardRun, str(job_id), with_for_update=True):
                    run.cards = [
                        with_image(card, status, url).stored() if card.eventCardId == card_id
                        else card.stored() for card in map(Card.model_validate, run.cards)
                    ]

        try:
            prompts = images.write_prompts(list(missing.values()))
        except Exception as error:  # noqa: BLE001
            logging.getLogger(__name__).warning("No image prompts: %s", type(error).__name__)
            for card_id in missing:
                show(card_id, "FAILED")
            return
        with Session(engine) as db:
            gpu_left = images.gpu_left(db)
        # The threads only talk to the image servers and S3. The database stays in this one.
        with ThreadPoolExecutor(len(missing)) as pool:
            work = {
                pool.submit(images.make, subject, prompt, gpu=n < gpu_left): card_id
                for n, ((card_id, subject), prompt) in enumerate(
                    zip(missing.items(), prompts, strict=True)
                )
            }
            for done in as_completed(work):
                if error := done.exception():
                    logging.getLogger(__name__).warning("No image: %s", type(error).__name__)
                    show(work[done], "FAILED")
                else:
                    image = done.result()
                    show(work[done], "READY", images.url(image.s3_key), image)
