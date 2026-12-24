"""Catalog candidate queries and order history for item editing."""

import base64
import json
from urllib.parse import quote

import httpx
from pydantic import BaseModel, ConfigDict, Field, ValidationError

from app.models.combination import CombinationGenerationCommand
from app.models.shopping import Shopping
from app.services.combination_editor import CombinationError, owned_combination_snapshot

MAX_SEARCH_PAGES = 200


def _encode_cursor(state: dict) -> str:
    raw = json.dumps(state, separators=(",", ":"), sort_keys=True).encode("utf-8")
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def _decode_cursor(token: str) -> dict:
    try:
        padded = token + "=" * (-len(token) % 4)
        state = json.loads(base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8"))
    except (ValueError, TypeError, UnicodeDecodeError):
        raise CombinationError(400, "VALIDATION_ERROR") from None
    if (
        not isinstance(state, dict)
        or state.get("p") not in ("ing", "src")
        or type(state.get("o")) is not int
        or state["o"] < 0
        or type(state.get("i")) is not bool
        or (state["p"] == "ing" and not state["i"])
    ):
        raise CombinationError(400, "VALIDATION_ERROR")
    cat_cursor = state.get("c")
    if cat_cursor is not None and (not isinstance(cat_cursor, str) or not cat_cursor.strip()):
        raise CombinationError(400, "VALIDATION_ERROR")
    fetch_size = state.get("f")
    if fetch_size is not None and (
        type(fetch_size) is not int or fetch_size < 1 or fetch_size > 100
    ):
        raise CombinationError(400, "VALIDATION_ERROR")
    return state


class Candidate(BaseModel):
    model_config = ConfigDict(strict=True)
    productId: str
    name: str
    brand: str | None = None
    imageUrls: list[str] = Field(default_factory=list)
    price: int | None = None
    discountPrice: int | None = None
    rating: float | None = None
    reviewCount: int | None = None
    saleStatus: str
    soldOut: bool | None
    categoryId: str | None = None
    categoryPath: list[str] = Field(default_factory=list)
    semanticId: str | None = None
    allergens: list[dict] = Field(default_factory=list)
    ingredients: list[dict] = Field(default_factory=list)
    catalogVersion: str | None = None
    sourceRevision: str | None = None

    @property
    def section(self):
        return (
            "SIDE"
            if any(
                word in part
                for part in self.categoryPath
                for word in ("과자", "간식", "음료", "생수", "스낵", "커피", "시리얼")
            )
            else "MAIN"
        )

    def review(self, safety):
        allergies, exclusions = safety
        names = [self.name, self.semanticId or ""]
        names += [i.get("name") or "" for i in self.ingredients]
        codes = {
            a.get("allergenCode")
            for a in self.allergens
            if a.get("allergenCode") and a.get("relationType") in (None, "CONTAINS", "MAY_CONTAIN")
        }
        warnings = []
        if codes & allergies or any(x in name for x in allergies if x for name in names):
            warnings.append("ALLERGY")
        if any(x in name for x in exclusions if x for name in names):
            warnings.append("CANNOT_EAT")
        return {
            "productId": self.productId,
            "skuId": None,
            "warnings": warnings,
            "allergyChecked": False,
            "name": self.name,
            "imageUrl": next(iter(self.imageUrls), None),
            "price": self.price,
            "discountPrice": self.discountPrice,
            "soldOut": self.soldOut,
            "saleStatus": self.saleStatus,
        }

    def display(self, safety):
        review = self.review(safety)
        return {
            k: review[k]
            for k in ("productId", "name", "imageUrl", "price", "discountPrice", "warnings")
        }


def snapshot(db, combination_id, owner):
    row = owned_combination_snapshot(db, combination_id, owner)
    try:
        command = db.get(CombinationGenerationCommand, row.id)
        profile = command.payload.get("profile", {}) if command else {}
        rid = row.calculation.get("requestId")
        shopping = db.get(Shopping, rid) if rid else None
        conditions = (
            shopping.payload.get("conditions") or {}
            if shopping and shopping.owner == owner
            else {}
        )
        allergies = {
            x
            for x in list(profile.get("allergyCodes") or [])
            + list(conditions.get("allergens") or [])
            if x
        }
        exclusions = {
            x
            for x in list(profile.get("exclusions") or []) + list(conditions.get("excludes") or [])
            if x
        }
        return row, (allergies, exclusions)
    finally:
        db.rollback()


async def request_data(client, method, path, headers, **kwargs):
    try:
        response = await client.request(method, path, headers=headers, **kwargs)
        if response.status_code == 400:
            raise CombinationError(400, "VALIDATION_ERROR")
        response.raise_for_status()
        body = response.json()
        if body["success"] is True and isinstance(body["data"]["items"], list):
            return body["data"]
    except CombinationError:
        raise
    except (httpx.HTTPError, KeyError, TypeError, ValueError):
        pass
    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")


class EditCatalog:
    def __init__(self, catalog):
        self.client = catalog.client
        self.headers = {"X-Internal-Key": catalog.internal_key}
        self.current = catalog.current

    async def fetch(self, ids):
        if not ids:
            return []
        data = await request_data(
            self.client,
            "POST",
            "/internal/v1/products/batch",
            self.headers,
            json={"productIds": ids},
        )
        try:
            rows = [Candidate.model_validate(i) for i in data["items"]]
        except ValidationError:
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        found = {i.productId: i for i in rows}
        if len(found) != len(rows) or set(ids) != set(found):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        return [found[i] for i in ids]

    async def lookup(self, pid):
        return (await self.fetch([pid]))[0]

    async def alternatives(self, source, sort, size, existing):
        if not source.categoryId:
            return []
        data = await request_data(
            self.client,
            "GET",
            "/internal/v1/products/candidates",
            self.headers,
            params={
                "categoryId": source.categoryId,
                "excludeSoldOut": "true",
                "sort": sort,
                "size": min(100, size + len(existing)),
            },
        )
        try:
            rows = [Candidate.model_validate(i) for i in data["items"]]
        except ValidationError:
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        return [
            p
            for p in rows
            if p.productId not in existing
            and p.categoryId == source.categoryId
            and p.soldOut is False
            and p.saleStatus == "ON_SALE"
            and p.discountPrice is not None
        ][:size]

    async def ingredient_candidates(
        self, keyword: str, section: str | None
    ) -> tuple[list[Candidate], bool]:
        try:
            response = await self.client.request(
                "GET",
                "/internal/v1/products/candidates",
                headers=self.headers,
                params={
                    "ingredient": keyword,
                    "excludeSoldOut": "false",
                    "sort": "POPULAR",
                    "size": 100,
                },
            )
            if response.status_code == 400:
                raise CombinationError(400, "VALIDATION_ERROR")
            if response.status_code == 503:
                try:
                    body = response.json()
                    code = (
                        (body.get("error") or {}).get("code") if isinstance(body, dict) else None
                    )
                except ValueError:
                    code = None
                if code == "INGREDIENT_DATA_NOT_READY":
                    return [], False
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
            response.raise_for_status()
            body = response.json()
            if body["success"] is not True or not isinstance(body["data"]["items"], list):
                raise ValueError("invalid envelope")
            rows = [Candidate.model_validate(i) for i in body["data"]["items"]]
        except CombinationError:
            raise
        except (httpx.HTTPError, KeyError, TypeError, ValueError, ValidationError):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        seen: set[str] = set()
        matched = []
        for p in rows:
            if p.productId in seen:
                continue
            seen.add(p.productId)
            if section is None or p.section == section:
                matched.append(p)
        return matched, True

    async def search(self, owner, keyword, section, cursor, size, safety):
        if cursor is None:
            phase, cat_cursor, skip = "ing", None, 0
            fetch_size = min(100, max(size * 2, 20)) if section is not None else min(100, size + 1)
            ing_matched, use_ingredient = await self.ingredient_candidates(keyword, section)
            if not use_ingredient:
                phase = "src"
        else:
            state = _decode_cursor(cursor)
            phase, cat_cursor, skip, use_ingredient = (
                state["p"],
                state.get("c"),
                state["o"],
                state["i"],
            )
            fetch_size = state.get("f") or (
                min(100, max(size * 2, 20)) if section is not None else min(100, size + 1)
            )
            if use_ingredient:
                ing_matched, ing_ready = await self.ingredient_candidates(keyword, section)
                if not ing_ready:
                    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
            else:
                ing_matched = []

        ing_ids = {p.productId for p in ing_matched}

        collected: list[tuple[Candidate, dict]] = []
        seen_ids: set[str] = set()

        if phase == "ing":
            for idx in range(skip, len(ing_matched)):
                candidate = ing_matched[idx]
                seen_ids.add(candidate.productId)
                collected.append((candidate, {"p": "ing", "c": None, "o": idx, "i": True}))
                if len(collected) > size:
                    break
            if len(collected) <= size:
                phase, cat_cursor, skip = "src", None, 0

        if phase == "src" and len(collected) <= size:
            visited_cursors: set[str | None] = set()
            for _ in range(MAX_SEARCH_PAGES):
                if cat_cursor in visited_cursors:
                    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
                visited_cursors.add(cat_cursor)
                params: dict[str, object] = {"keyword": keyword, "size": fetch_size}
                if cat_cursor:
                    params["cursor"] = cat_cursor
                page = await request_data(
                    self.client,
                    "GET",
                    "/api/v1/products/search",
                    {"X-User-Id": owner},
                    params=params,
                )
                try:
                    ids = list(dict.fromkeys(i["productId"] for i in page["items"]))
                    page_has_next = page["hasNext"]
                    page_next_cursor = page.get("nextCursor")
                    if type(page_has_next) is not bool or (page_has_next and not page_next_cursor):
                        raise TypeError
                except (TypeError, KeyError):
                    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None

                rows = await self.fetch(ids)
                page_matches = [
                    p
                    for p in rows
                    if p.productId not in ing_ids and (section is None or p.section == section)
                ]
                for idx in range(skip, len(page_matches)):
                    candidate = page_matches[idx]
                    if candidate.productId in seen_ids:
                        continue
                    seen_ids.add(candidate.productId)
                    collected.append(
                        (
                            candidate,
                            {
                                "p": "src",
                                "c": cat_cursor,
                                "o": idx,
                                "f": fetch_size,
                                "i": use_ingredient,
                            },
                        )
                    )
                    if len(collected) > size:
                        break
                if len(collected) > size or not page_has_next:
                    break
                if page_next_cursor in visited_cursors:
                    raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
                cat_cursor = page_next_cursor
                skip = 0
            else:
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")

        if cursor is None and not use_ingredient and not collected:
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")

        if len(collected) > size:
            page_items = [p for p, _ in collected[:size]]
            has_next = True
            next_cursor = _encode_cursor(collected[size][1])
        else:
            page_items = [p for p, _ in collected]
            has_next = False
            next_cursor = None

        return {
            "items": [
                dict(
                    **p.display(safety),
                    brand=p.brand,
                    soldOut=p.soldOut is not False or p.saleStatus != "ON_SALE",
                )
                for p in page_items
            ],
            "nextCursor": next_cursor,
            "hasNext": has_next,
        }


async def purchases(settings, owner, ids):
    unique_ids = list(dict.fromkeys(ids))
    if not unique_ids:
        return set()
    if not settings.order_service_url.strip():
        raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
    async with httpx.AsyncClient(
        base_url=settings.order_service_url, timeout=2, trust_env=False
    ) as client:
        data = await request_data(
            client,
            "POST",
            f"/internal/v1/users/{quote(owner, safe='')}/purchased-products/check",
            {"X-Internal-Key": settings.internal_key},
            json={"productIds": unique_ids},
        )
    expected = set(unique_ids)
    seen: dict[str, bool] = {}
    for row in data["items"]:
        if not isinstance(row, dict):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        pid = row.get("productId")
        purchased = row.get("purchased")
        if (
            not isinstance(pid, str)
            or pid not in expected
            or pid in seen
            or type(purchased) is not bool
        ):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        seen[pid] = purchased
    if set(seen) != expected:
        raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
    return {pid for pid, bought in seen.items() if bought}
