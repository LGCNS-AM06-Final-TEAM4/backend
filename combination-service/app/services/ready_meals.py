"""Meal kits and prepared food for 조리모드 (PREPARED): one product, or one per requested dish, a card.

The list is part of the private data file. Price, sale status and picture are never in it: they are
read from Catalog when the cards are made, so a card shows something that can be bought.
"""

import re
from functools import cached_property
from itertools import zip_longest
from types import SimpleNamespace
from typing import Literal, NamedTuple

import httpx
from pydantic import BaseModel, ConfigDict, Field

from app.services.allergens import (
    DIET_WORDS,
    NOT_VEGAN,
    compact,
    exclusion_codes,
    label_codes,
    normalize_allergy_codes,
    product_has,
    with_covered_foods,
)
from app.services.card_jobs import TYPES
from app.services.combination_calculator import avoid_exclusions, candidate_exclusions
from app.services.combination_catalog import (
    CatalogCandidateProvider,
    CatalogError,
    CombinationCandidate,
    parse_product_batch,
)
from app.services.quantity_policy import CORE, one_unit_allowed
from app.services.situations import CAMPAIGN_FITS, DISH_GROUPS, DISH_KINDS, find_situation

# Kinds in the order a request without a situation of its own is offered them.
KINDS = {
    "MAIN": "간편식", "SOUP": "간편식", "NOODLE": "간편식", "RICE": "간편식", "KIT": "밀키트",
    "SNACK": "간편식", "SALAD": "델리", "SIDE": "반찬", "SWEET": "간식",
}
# Words for ready meals in general, not for a dish.
ANY_READY_MEAL = frozenset({"밀키트", "간편식", "완제품", "즉석식품", "냉동식품"})
# Fish stock and the like need no allergen label, so only a name can say that a meal has no animals.
PLANT_DIETS = frozenset({"비건", "채식"})
PLANT_MEAL = re.compile("비건|식물성|채식")
# Sold cooked, these are hot more often than not, and few products carry a label for it.
USUALLY_SPICY = re.compile(
    r"닭발|아[귀구]찜|똠얌|비빔국수|해장국|감자탕|(?:낙지|오징어|[주쭈]꾸미|순대|곱창|막창)볶음"
)
AMOUNT_ON = re.compile(
    r"\s*(?<![\d.+])\d+(?:\.\d+)?\s*(?:kg|g|ml|l|인분|인|종|개입|개|입|팩|봉지|봉|세트|포|구|매)(?:(?=x\d)|(?![가-힣a-z])).*$",
    re.IGNORECASE,
)
SET_WORD = re.compile(r"\s*(?:밀키트|키트|만들기|세트)$")


class ReadyMeal(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True)

    productId: str = Field(min_length=1, pattern=r"^\S(?:.*\S)?$")
    name: str = Field(min_length=1, pattern=r"^\S(?:.*\S)?$")
    kind: Literal[tuple(KINDS)]
    # False: only for a dish that was asked for or a situation that names it, like a cake.
    autoPick: bool
    # The buyer picks one of several kinds, so another product is offered first.
    hasOptions: bool
    # What the product name says. Only shown: a card is one package, whatever the headcount.
    servings: int | None = Field(ge=1, le=100)
    popularity: float = Field(ge=0, allow_inf_nan=False)
    containsCodes: list[str]
    mayContainCodes: list[str]
    # False: the source has no allergen text, so "no codes" says nothing.
    allergensKnown: bool

    @cached_property
    def dish(self):
        return dish_name(self.name)

    @cached_property
    def title(self):
        """The dish with its brand, which tells two products of one dish apart."""
        brand = re.match(r"\[[^\]]+\]", self.name)
        return f"{brand[0]} {self.dish}" if brand else self.dish

    @property
    def semantic_id(self):
        return "READY-" + self.productId


def dish_name(name):
    """"[브랜드] 소고기 미역국 460g (냉장)" is "소고기 미역국"."""
    bare = " ".join(re.sub(r"\[[^\]]*\]|\([^)]*\)", " ", name).split())
    short = SET_WORD.sub("", AMOUNT_ON.sub("", bare)).strip(" ,-_*/+&")
    return short or bare or name


class Pick(NamedTuple):
    meals: tuple[ReadyMeal, ...]
    campaign: bool = False


class ReadyMeals:
    def __init__(self, rows, catalog_version, policy):
        self.catalog_version, self.policy = catalog_version, policy
        self.by_id = {row.productId: row for row in rows if one_unit_allowed(policy, [CORE])}
        self.dishes = {key: compact(row.dish) for key, row in self.by_id.items()}
        self.ranked = sorted(
            self.by_id.values(),
            key=lambda r: (not r.autoPick, r.hasOptions, -r.popularity, r.productId),
        )

    def links(self):
        """What the worker needs to ask Catalog for a meal, as for an ingredient."""
        return {
            row.semantic_id: SimpleNamespace(name=row.dish, productIds=[row.productId])
            for row in self.by_id.values()
        }

    @staticmethod
    def _avoid(conditions):
        """(words, allergens that rule out by label, foods to look for in names)"""
        excludes = with_covered_foods({compact(term) for term in conditions["excludes"]})
        allergens = {compact(term) for term in conditions["allergens"]}
        return (
            (excludes | allergens) - DIET_WORDS,
            label_codes(excludes, allergens),
            normalize_allergy_codes(allergens) | exclusion_codes(excludes),
        )

    def _allowed(self, conditions):
        """Meals without the foods to avoid.

        Nothing can be left out of a ready meal and its name does not tell all that is in it. So
        when a food with an allergen label is to be avoided, only labelled meals are offered.
        """
        terms, by_label, by_name = self._avoid(conditions)
        plants_only = not PLANT_DIETS.isdisjoint(compact(term) for term in conditions["excludes"])
        labelled_only = bool(by_label or by_name - {"SPICY"} and not plants_only)
        avoided = by_label | by_name - {"SPICY"}

        def label_tells(row):
            """Some labels only name what the factory also handles. What such a list leaves out may
            well be in the food, so it only clears the foods it names."""
            return row.allergensKnown and (row.containsCodes or avoided.issubset(row.mayContainCodes))

        endings = tuple(end for term in terms for end in DISH_KINDS.get(term, ()))
        return [
            row for row in self.ranked
            if (not labelled_only or label_tells(row))
            and (not plants_only or PLANT_MEAL.search(NOT_VEGAN.sub("", compact(row.name))))
            and not ("SPICY" in by_name and USUALLY_SPICY.search(self.dishes[row.productId]))
            and by_label.isdisjoint(row.containsCodes + row.mayContainCodes)
            and by_name.isdisjoint(row.containsCodes)
            and not self.dishes[row.productId].endswith(endings or ("\0",))
            and not product_has(
                row.name, (row.dish,), terms, by_name, row.containsCodes + row.mayContainCodes
            )
        ]

    def _ending(self, word, meals):
        return [row for row in meals if self.dishes[row.productId].endswith(word)]

    def _from_menus(self, menus, meals):
        """One meal per entry first, then the next best of the same entries."""
        options = [[row for word in menu for row in self._ending(word, meals)] for menu in menus]
        return [row for place in zip_longest(*options) for row in place if row is not None]

    def _for_dish(self, dish, meals):
        if dish in DISH_GROUPS:
            return self._distinct(self._from_menus(DISH_GROUPS[dish], meals))
        if len(dish) > 3 and dish.endswith("요리"):
            dish = dish.removesuffix("요리")
        named = [row for row in meals if len(dish) > 1 and dish in self.dishes[row.productId]]
        return self._distinct(self._ending(dish, meals) or named)

    def _for_situation(self, situation, meals, said):
        known = find_situation(situation)
        baking = bool(known and known.baking)
        if baking:  # A meal is no answer to "I want something sweet", nor is 닭강정 to 강정.
            meals = [row for row in meals if row.kind == "SWEET"]
        rows = self._from_menus(known.menus_for("PREPARED", said) if known else (), meals)
        if not baking:
            automatic = [row for row in meals if row.autoPick]
            by_kind = [[row for row in automatic if row.kind == kind] for kind in KINDS]
            rows += [row for place in zip_longest(*by_kind) for row in place if row is not None]
        return self._distinct(rows)

    def _distinct(self, rows):
        found = {}
        for row in rows:
            found.setdefault(compact(row.title), row)
        return list(found.values())

    def _lists(self, conditions, campaign, said, only=None):
        """(meals for each requested dish or for the situation, meals of the 기획전)"""
        meals = [r for r in self._allowed(conditions) if only is None or r.productId in only]
        dishes = dict.fromkeys(compact(dish) for dish in conditions["dishes"])
        dishes = [dish for dish in dishes if dish not in ANY_READY_MEAL]
        if dishes:
            return [self._for_dish(dish, meals) for dish in dishes], []
        known, special = find_situation(conditions["situation"]), []
        if campaign and known and known.label in CAMPAIGN_FITS:
            menus = find_situation(campaign).menus_for("PREPARED")
            special = self._distinct(self._from_menus(menus, meals))
        return [self._for_situation(conditions["situation"], meals, said)], special

    def _picks(self, conditions, campaign, said, only):
        """At most four different cards. Fewer when fewer meals are left, and never a repeat."""
        lists, special = self._lists(conditions, campaign, said, only)
        if not all(lists):  # Never silently drop a dish the user asked for.
            return []
        if len(lists) > 1:
            count = min(len(TYPES), max(map(len, lists)))
            sets = [[rows[turn % len(rows)] for rows in lists] for turn in range(count)]
        else:
            known = None if conditions["dishes"] else find_situation(conditions["situation"])
            size = known.dishes_per_card if known else 1
            count = min(len(TYPES), len(lists[0]) // size)
            sets = [lists[0][turn::count][:size] for turn in range(count)]
        picks = [Pick(tuple({row.productId: row for row in rows}.values())) for rows in sets]
        shown = {self.dishes[row.productId] for pick in picks[:3] for row in pick.meals}
        extra = next((r for r in special if self.dishes[r.productId] not in shown), None)
        if extra:  # Second, where the SEASON card is. The others keep the first meals.
            picks.insert(1, Pick((extra,), True))
        return picks[:len(TYPES)]

    def choose(self, conditions, campaign, current, said=""):
        """(picks, {product ID: current facts}). current(ids) asks Catalog.

        `said` is what the user wrote, for the kinds of an occasion the situation does not tell apart.
        """
        lists, special = self._lists(conditions, campaign, said)
        order = [row for place in zip_longest(*lists, special) for row in place if row]
        ids = list(dict.fromkeys(row.productId for row in order))[:CatalogCandidateProvider.BATCH_SIZE]
        if not ids:
            return [], {}
        terms, by_label, by_name = self._avoid(conditions)
        avoid = SimpleNamespace(
            avoid_terms=terms, avoid_allergen_codes=by_label, avoid_name_codes=by_name
        )
        facts = {}
        for row in current(ids):
            if row.catalog_version != self.catalog_version:
                raise CatalogError("CATALOG_VERSION_MISMATCH")  # The combination would fail too.
            # The checks of the worker, so a card does not lead to a combination it refuses.
            sellable = set(candidate_exclusions(row, None)) <= {"SEMANTIC_ID_MISMATCH"}
            if sellable and not avoid_exclusions(row, avoid):
                facts[row.product_id] = row
        budget = conditions["budget"]["amountKrw"] if conditions.get("budget") else None
        within = {
            key for key, row in facts.items()
            if not budget or row.selling_price_krw <= budget
        }
        # Over budget is still better than no answer.
        picks = (
            self._picks(conditions, campaign, said, within)
            or self._picks(conditions, campaign, said, facts)
        )
        return picks, facts

    def build(self, product_ids, conditions):
        """The calculation input of a card, or None when the file no longer has its products."""
        meals = [self.by_id.get(key) for key in product_ids]
        if not meals or None in meals:
            return None
        lines = [
            {
                "lineId": f"{row.semantic_id}:L1", "name": row.dish, "semanticId": row.semantic_id,
                # No amount: the calculator then buys one package and marks it as not converted.
                "quantity": None, "unit": None, "pantryEligible": False, "tags": [CORE],
            }
            for row in meals
        ]
        terms, by_label, by_name = self._avoid(conditions)
        return {
            "catalogVersion": self.catalog_version,
            "recipeNames": list(dict.fromkeys(row.dish for row in meals)),
            "recipe": {
                "recipeId": "+".join(row.semantic_id for row in meals),
                "baseServings": conditions["headcount"], "ingredients": lines,
            },
            "packageSpecs": {
                row.productId: {
                    "semanticId": row.semantic_id, "verified": True, "quantity": "1", "unit": "ea",
                }
                for row in meals
            },
            "lineRoles": {line["lineId"]: "MAIN" for line in lines},
            "quantityPolicy": self.policy,
            "avoid": {
                "allergenCodes": sorted(by_label), "terms": sorted(terms),
                "nameCodes": sorted(by_name),
            },
        }


class CurrentProducts:
    """Catalog facts for the cards. The cards are made in a thread, so this waits for the answer."""

    def __init__(self, settings, transport=None):
        self.settings, self.transport = settings, transport

    def __call__(self, ids) -> tuple[CombinationCandidate, ...]:
        with httpx.Client(
            base_url=self.settings.catalog_service_url, timeout=10, trust_env=False,
            transport=self.transport,
        ) as client:
            for last in (False, True):
                try:
                    response = client.post(
                        "/internal/v1/products/batch",
                        headers={"X-Internal-Key": self.settings.internal_key},
                        json={"productIds": ids},
                    )
                    return parse_product_batch(response, ids)
                except httpx.HTTPError:
                    if last:
                        raise CatalogError("CATALOG_UNAVAILABLE") from None
                except CatalogError as error:
                    if last or error.code != "CATALOG_UNAVAILABLE" or response.status_code < 500:
                        raise
