"""Request-scoped EVENT_CARDS persistence. No polling or separate queue."""

import logging
from concurrent.futures import FIRST_COMPLETED, ThreadPoolExecutor, wait
from dataclasses import asdict
from datetime import date, datetime, timedelta, timezone
from time import sleep, time
from uuid import UUID, uuid4

from pydantic import ValidationError
from sqlalchemy import JSON, Double, ForeignKey, String, update
from sqlalchemy.orm import Mapped, Session, mapped_column

from app.core.database import Base
from app.models.shopping import Shopping
from app.services.card_images import CLAIM_SECONDS, ImageServerError, rejected_urls, subject_of
from app.services.card_jobs import TYPES, Card, Job, Snapshot
from app.services.job_completion import publish_if_running
from app.services.ready_meals import KINDS
from app.services.situations import campaign_near
from app.services.withdrawal_guard import is_user_withdrawn, user_withdrawal_lock

log = logging.getLogger(__name__)
IMAGE_POLL_SECONDS = 1  # How often to look for an image another request is making.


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


def season_of(day: date) -> tuple[str, str]:
    return (
        ("겨울", "따뜻한 국물 중심"),
        ("봄", "산뜻한 제철 채소 중심"),
        ("여름", "불 사용을 줄인 시원한"),
        ("가을", "수확철 재료 중심"),
    )[day.month % 12 // 3]


def asked_for(c) -> list[str]:
    """What the user asked for, as the PERSONAL card says it.

    Recipes and products have no cooking time, and a recipe is not chosen by the budget. So the time
    is left out and the budget is no promise.
    """
    budget = c["budget"]["amountKrw"]
    preferences = [f"예산 {budget:,}원 참고"] if budget else []
    if c["excludes"] or c["allergens"]:
        preferences.append("제외 재료와 알레르기 조건 반영 요청")
    return preferences


def card_facts(snapshot: Snapshot, campaign: tuple[str, date] | None = None) -> dict[str, str]:
    """What is certain about each kind of card. An AI sentence follows it."""
    servings = f"{snapshot.conditions['headcount']}인분"
    facts = dict.fromkeys(TYPES, servings)
    facts["PERSONAL"] = " · ".join([servings, *asked_for(snapshot.conditions)])
    if campaign:
        name, day = campaign
        facts["SEASON"] = f"{day.month}월 {day.day}일 {name} · {servings}"
    return facts


def generate_cards(snapshot: Snapshot, campaign: tuple[str, date] | None = None) -> tuple[Card, ...]:
    c = snapshot.conditions
    season, theme = season_of(cooking_day(c))
    occasion = c["situation"]
    servings = f"{c['headcount']}인분"
    dishes = ", ".join(c["dishes"][:2]) or occasion
    preferences = asked_for(c)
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


def ready_cards(ready, current, snapshot):
    """Cards for ready meals. The picture is the one of the product, so none is ever made."""
    conditions = snapshot.conditions
    campaign = campaign_near(cooking_day(conditions))
    picks, facts = ready.choose(
        conditions, campaign and campaign[0], current, snapshot.utterance
    )
    if not any(pick.campaign for pick in picks):
        campaign = None
    cards = []
    for card, pick in zip(generate_cards(snapshot, campaign), picks):
        card = card.model_copy(update={
            "title": f"{card.title} · {', '.join(meal.title for meal in pick.meals)}",
            "description": " / ".join(map(ready_description, pick.meals)),
            "meals": tuple(meal.productId for meal in pick.meals),
        })
        try:
            card = with_image(card, "READY", facts[pick.meals[0].productId].image_url)
        except ValidationError:  # No picture, or not a web address. The card is shown without one.
            log.warning("Ready meal without a usable picture: %s", pick.meals[0].productId)
        cards.append(card)
    return tuple(cards)


def ready_description(meal):
    amount = f"{meal.servings}인분 상품 1개" if meal.servings else "상품 1개"
    return f"{KINDS[meal.kind]} · {amount}"


def with_image(card, status, url=None):
    return Card.model_validate({**card.stored(), "imageStatus": status, "imageUrl": url})


class EventRuntime:
    def __init__(
        self, recipes=lambda: None, images=lambda: None, products=lambda: None, texts=lambda: None
    ):
        self.recipes = recipes  # Read when cards are made, so startup needs no recipe data.
        self.images = images
        self.products = products  # Current Catalog facts, for the cards of ready meals.
        self.texts = texts  # Writes the card texts. Without it the fixed texts stay.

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
        cards = [Card.model_validate(card) for card in run.cards]
        rejected = rejected_urls(db, [str(card.imageUrl) for card in cards if card.imageUrl])
        return Job(
            job_id,
            Snapshot(**run.snapshot),
            status,
            cards=tuple(
                # A server that stopped halfway leaves images nobody is making any more.
                with_image(card, "FAILED")
                if card.imageStatus == "PENDING" and run.deadline <= time()
                or str(card.imageUrl) in rejected else card
                for card in cards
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
            # Without recipe data or a list of ready meals the text stays general.
            cooking = snapshot.cook_mode == "COOK"
            menu = getattr(self.recipes(), "menu", None) if cooking else None
            ready = None if cooking else getattr(self.recipes(), "ready", None)
            asked = (snapshot.conditions, snapshot.cook_mode)
            campaign = campaign_near(cooking_day(snapshot.conditions)) if menu else None
            if campaign and not menu("SEASON", *asked, campaign[0]):
                campaign = None  # No dish of that day fits the conditions or the situation.
            cards = (
                ready_cards(ready, self.products(), snapshot) if ready
                else generate_cards(snapshot, campaign)
            )
            if menu:
                cards = with_menus(
                    cards, lambda kind: menu(kind, *asked, *([campaign[0]] if campaign else []))
                )
            if texts := self.texts():
                cards = texts.write(
                    cards, snapshot, season_of(cooking_day(snapshot.conditions))[0],
                    card_facts(snapshot, campaign),
                )
            images, missing = self.images() if menu else None, {}
            dishes = getattr(self.recipes(), "dishes", None) if menu else None
            if images and images.can_show and dishes:
                cards, missing = self.find_images(engine, images, cards, snapshot, dishes)
            with Session(engine) as db, db.begin(), user_withdrawal_lock(db, snapshot.owner):
                if is_user_withdrawn(db, snapshot.owner):
                    return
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
            with Session(engine) as db, db.begin(), user_withdrawal_lock(db, snapshot.owner):
                if not is_user_withdrawn(db, snapshot.owner):
                    self.transition(db, job_id, snapshot.owner, "FAILED")
            return
        if published and missing:  # The cards are on the screen already. Their images follow.
            self.make_images(engine, images, job_id, missing, owner=snapshot.owner)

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
    def make_images(engine, images, job_id, missing, *, owner: str | None = None):
        """Fill the images in one by one, so the first does not wait for the last."""
        ImageWork(engine, images, str(job_id), missing, owner=owner).run()


class ImageWork:
    """Makes the images of one job. An image another request is making is waited for instead.

    The threads only talk to the image servers and S3. The database stays in the calling thread.
    A database error on one image never stops the others.
    """

    def __init__(self, engine, images, job_id, missing, *, owner: str | None = None):
        self.engine, self.images, self.job_id, self.owner = engine, images, job_id, owner
        self.cards_of = {}  # Two cards of one job may show the same image too.
        for card_id, subject in missing.items():
            self.cards_of.setdefault(subject.key, (subject, []))[1].append(card_id)
        self.running = {}
        self.waiting = []  # subjects another request is making
        self.unsaved = []  # (subject, image) stored in S3 but not in the database yet
        self.until = time() + CLAIM_SECONDS

    def run(self):
        mine = []
        for subject, _ in self.cards_of.values():
            (mine if self.apart(self.is_mine, subject) else self.waiting).append(subject)
        try:
            with ThreadPoolExecutor(max(len(mine), 1)) as pool:
                for subject, prompt in self.prompts(mine):
                    self.apart(self.ask_next, pool, subject, prompt, self.images.servers)
                self.finish(pool)
        finally:
            self.apart(self.release_all)

    @staticmethod
    def apart(step, *args):
        """Do one step for one image. An error is logged and stays with that image."""
        try:
            return step(*args)
        except Exception as error:  # noqa: BLE001
            log.warning("Card image step %s failed: %s", step.__name__, type(error).__name__)
            return None

    def is_mine(self, subject):
        with Session(self.engine) as db, db.begin():
            return self.images.claim(db, subject, self.job_id)

    def release_all(self):
        with Session(self.engine) as db, db.begin():
            self.images.release(db, self.job_id)

    def find(self, subject):
        with Session(self.engine) as db:
            return self.images.find(db, subject)

    def prompts(self, mine):
        """(subject, prompt) of the images to make. The cards of the others are settled here."""
        left = []
        for subject in mine:
            # It may have been finished between the first look and the claim.
            if key := self.apart(self.find, subject):
                self.apart(self.show, subject, "READY", key)
            else:
                left.append(subject)
        if not left:
            return []
        try:
            return list(zip(left, self.images.write_prompts(left), strict=True))
        except Exception as error:  # noqa: BLE001
            log.warning("No image prompts: %s", type(error).__name__)
            for subject in left:
                self.apart(self.show, subject, "FAILED")
            return []

    def ask_next(self, pool, subject, prompt, servers):
        """Ask the first of these servers that can take the image. None can: the card has none."""
        for place, server in enumerate(servers, 1):
            # Taken only now, so an image made elsewhere never holds one.
            with Session(self.engine) as db, db.begin():
                day = self.images.reserve(db, server)
            if not day:
                log.warning("No %s images left for today", server)
                continue
            future = pool.submit(self.images.make, subject, prompt, server)
            self.running[future] = (subject, prompt, server, servers[place:], day)
            return
        self.show(subject, "FAILED")

    def finish(self, pool):
        while self.running or self.waiting or self.unsaved:
            others = self.waiting or self.unsaved
            if self.running:
                done, _ = wait(
                    self.running, IMAGE_POLL_SECONDS if others else None, FIRST_COMPLETED
                )
                for future in done:
                    self.apart(self.settle, pool, future)
            else:
                sleep(IMAGE_POLL_SECONDS)
            # The same stored image is saved again, so it is not made twice.
            self.unsaved = [work for work in self.unsaved if not self.apart(self.save, *work)]
            self.waiting = [s for s in self.waiting if not self.apart(self.arrived, s)]
            if time() > self.until:
                for _, image in self.unsaved:
                    log.error("Card image left without a row: %s", image.s3_key)
                for subject in [*self.waiting, *(subject for subject, _ in self.unsaved)]:
                    self.apart(self.show, subject, "FAILED")
                self.waiting, self.unsaved = [], []

    def settle(self, pool, future):
        subject, prompt, server, servers, day = self.running.pop(future)
        try:
            image = future.result()
        except ImageServerError as error:
            log.warning("No image from %s", error)
            if not error.spent:
                self.apart(self.give_back, server, day)
            self.ask_next(pool, subject, prompt, servers)
        except Exception as error:  # noqa: BLE001 - another server cannot help, like a full bucket
            log.warning("Image not stored: %s", type(error).__name__)
            self.show(subject, "FAILED")
        else:
            if not self.apart(self.save, subject, image):
                self.unsaved.append((subject, image))

    def give_back(self, server, day):
        with Session(self.engine) as db, db.begin():
            self.images.give_back(db, server, day)

    def save(self, subject, image):
        """Save the row of a stored image and show it. True when nothing is left to do.

        The claim is ended in the same transaction. When another request has taken it over, that
        one decides the image and this one is dropped.
        """
        with Session(self.engine) as db, db.begin():
            mine = self.images.release(db, self.job_id, subject)
            if mine:
                db.merge(image)  # A copy, so the image can be saved again after an error.
                db.flush()
                self.set_cards(db, subject, "READY", image.s3_key)
        if not mine:
            log.warning("Card image dropped, its claim was taken over: %s", image.s3_key)
            self.waiting.append(subject)
        return True

    def arrived(self, subject):
        """True when the other request is done. It ends its claim together with saving the image."""
        with Session(self.engine) as db:
            claimed = self.images.is_claimed(db, subject)
        key = self.find(subject)  # Looked up after the claim, so no image is missed.
        if key or not claimed:
            self.show(subject, "READY" if key else "FAILED", key)
        return bool(key) or not claimed

    def show(self, subject, status, key=None):
        with Session(self.engine) as db, db.begin():
            self.images.release(db, self.job_id, subject)
            self.set_cards(db, subject, status, key)

    def set_cards(self, db, subject, status, key):
        card_ids = self.cards_of[subject.key][1]
        url = self.images.url(key) if key else None
        if self.owner is not None:
            with user_withdrawal_lock(db, self.owner):
                if is_user_withdrawn(db, self.owner):
                    return
                if run := db.get(CardRun, self.job_id, with_for_update=True):
                    run.cards = [
                        (
                            with_image(card, status, url) if card.eventCardId in card_ids else card
                        ).stored()
                        for card in map(Card.model_validate, run.cards)
                    ]
            return
        # The request may be gone by now.
        if run := db.get(CardRun, self.job_id, with_for_update=True):
            run.cards = [
                (with_image(card, status, url) if card.eventCardId in card_ids else card).stored()
                for card in map(Card.model_validate, run.cards)
            ]
