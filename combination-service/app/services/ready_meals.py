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
    labels_tell,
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
from app.services.situations import (
    BAKING,
    CAKE,
    CAMPAIGN_FITS,
    DISH_GROUPS,
    DISH_KINDS,
    READY_GROUPS,
    find_situation,
)

# Kinds in the order a request without a situation of its own is offered them.
KINDS = {
    "MAIN": "간편식", "SOUP": "간편식", "NOODLE": "간편식", "RICE": "간편식", "KIT": "밀키트",
    "SNACK": "간편식", "SALAD": "델리", "SIDE": "반찬", "SWEET": "간식",
}
# Words for ready meals in general, not for a dish.
ANY_READY_MEAL = frozenset({"밀키트", "간편식", "완제품", "즉석식품", "냉동식품"})
# Fish stock and the like need no allergen label, so only a name can say that a meal has no animals.
PLANT_DIETS = frozenset({"비건", "채식"})
# Meals tried for all cards of one request together. Dishes that share products have too many sets.
MAX_TRIES = 500
PLANT_MEAL = re.compile("비건|식물성|채식")
# Sold cooked, these are hot more often than not, and few products carry a label for it.
USUALLY_SPICY = re.compile(
    r"닭발|아[귀구]찜|똠얌|비빔국수|해장국|감자탕|(?:낙지|오징어|[주쭈]꾸미|순대|곱창|막창)볶음"
)
# Products that say the dish in other words, as endings of their names and best first.
OTHER_NAMES = {
    "짜장면": ("짜장면", "자장면"),
    "수육": ("수육", "보쌈"),
    "삼겹살": ("삼겹살", "통삼겹"),
    "비빔국수": ("비빔국수", "비빔막국수", "비빔면"),
    "장어구이": ("장어구이", "양념장어", "민물장어"),
    "장어": ("장어구이", "양념장어", "민물장어"),
    "냉이된장국": ("냉이된장국", "냉이된장찌개"),
    "초콜릿": ("초콜릿", "초콜렛"),
    "사탕": ("사탕", "캔디"),
    "캔디": ("캔디", "사탕"),
    "빼빼로": ("초코스틱", "초코스틱만들기"),
}
# "감자전" is also "감자채전", and "소고기죽" is also "소고기야채죽".
FOOD_AND_KIND = re.compile(r"(..+)(죽|전|밥|국|탕|찌개|구이)")
SWEETS_OF = re.compile(r"(.+)(?:디저트|간식)")
# Another dish that ends the same.
NOT_THIS = {"수육": re.compile("탕수육")}
# Offered after the plain ones when the dish or the situation only says how the name ends.
UNUSUAL = {
    "스테이크": re.compile("함박"),
    "불고기": re.compile("오삼|오리|돼지"),
    "갈비찜": re.compile("매운|치즈"),
    "잡채": re.compile("어묵|중화풍|매콤|떡잡채"),
    "짬뽕": re.compile("크림"),
}
# To bake at home rather than to eat as it is.
DIY = re.compile("만들기|생지|믹스")
PANCAKE_MIX = re.compile("핫케[이익]|팬케[이익]|와플|호떡")
# One slice is no gift. A name that also tells a number, like 80g X 2개입, is not one slice.
SLICE_OF = (*CAKE, "타르트")
ONE_WEIGHT = re.compile(r"(?<![\d.])(\d+(?:\.\d+)?)\s*g(?![a-z])", re.IGNORECASE)
MANY = re.compile(r"\d\s*(?:개|입|구|봉|팩)|[x*×]\s*\d", re.IGNORECASE)
SLICE_GRAMS = 150
WANTS_LIGHT = re.compile(r"칼로리|다이어트|저당|혈당|설탕")
LIGHT = re.compile(r"곤약|저당|저칼로리|라이틀리|무가당|무설탕|설탕을넣지않은|\d+kcal", re.IGNORECASE)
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


def one_slice(row):
    if not compact(row.dish).endswith(SLICE_OF):
        return False
    weights = ONE_WEIGHT.findall(row.name)
    small = len(weights) == 1 and float(weights[0]) <= SLICE_GRAMS and not MANY.search(row.name)
    return "조각" in row.name or small


class Pick(NamedTuple):
    meals: tuple[ReadyMeal, ...]
    campaign: bool = False


class ReadyMeals:
    def __init__(self, rows, catalog_version, policy):
        self.catalog_version, self.policy = catalog_version, policy
        self.by_id = {row.productId: row for row in rows if one_unit_allowed(policy, [CORE])}
        self.dishes = {
            key: compact(row.dish).replace("쇠고기", "소고기") for key, row in self.by_id.items()
        }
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

    def _allowed(self, conditions, meals=None):
        """Those of `meals`, or of all, without the foods to avoid.

        Nothing can be left out of a ready meal and its name does not tell all that is in it. So
        when a food with an allergen label is to be avoided, only labelled meals are offered.
        """
        if not all(map(labels_tell, conditions["allergens"])):
            return []  # Nothing tells which meals are free of sesame or kiwi.
        terms, by_label, by_name = self._avoid(conditions)
        plants_only = not PLANT_DIETS.isdisjoint(compact(term) for term in conditions["excludes"])
        # The name tells what is fit for a plant diet. The label has to tell about everything else.
        others = [term for term in conditions["excludes"] if compact(term) not in PLANT_DIETS]
        _, by_label_left, by_name_left = self._avoid({**conditions, "excludes": others})
        avoided = by_label_left | by_name_left - {"SPICY"}

        def label_tells(row):
            """Some labels only name what the factory also handles. What such a list leaves out may
            well be in the food, so it only clears the foods it names."""
            return row.allergensKnown and (row.containsCodes or avoided.issubset(row.mayContainCodes))

        endings = tuple(end for term in terms for end in DISH_KINDS.get(term, ()))
        return [
            row for row in (self.ranked if meals is None else meals)
            if (not avoided or label_tells(row))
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
        other, unusual = NOT_THIS.get(word), UNUSUAL.get(word)
        rows = [
            row for row in meals
            if (name := self.dishes[row.productId]).endswith(word)
            and not (other and other.search(name))
        ]
        if unusual:
            rows.sort(key=lambda row: bool(unusual.search(self.dishes[row.productId])))
        return rows

    def _from_menus(self, menus, meals):
        """One meal per entry first, then the next best of the same entries."""
        options = [[row for word in menu for row in self._ending(word, meals)] for menu in menus]
        return [row for place in zip_longest(*options) for row in place if row is not None]

    def _to_bake(self, word, meals, christmas):
        """Mixes, dough and kits for it. A pancake mix makes no cake."""
        return [
            row for row in meals
            if row.kind == "SWEET" and DIY.search(row.name) and word in compact(row.name)
            and not (word in CAKE and PANCAKE_MIX.search(compact(row.name)))
            and (christmas or "크리스마스" not in row.name)
        ]

    def _for_dish(self, dish, meals, bake_for=None):
        """`bake_for`: the situation, when the user wants to bake the dish."""
        if dish in READY_GROUPS:
            return self._from_menus(READY_GROUPS[dish], meals)
        if sweets := SWEETS_OF.fullmatch(dish):
            found = [
                row for row in meals
                if row.kind == "SWEET" and sweets[1] in self.dishes[row.productId]
            ]
            if found:
                return found
        if dish in DISH_GROUPS:
            return self._from_menus(DISH_GROUPS[dish], meals)
        dish = dish.replace("쇠고기", "소고기")
        if len(dish) > 3 and dish.endswith("요리"):
            dish = dish.removesuffix("요리")
        rows = [row for word in OTHER_NAMES.get(dish, (dish,)) for row in self._ending(word, meals)]
        if parts := FOOD_AND_KIND.fullmatch(dish):
            food, kind = parts.groups()
            rows += [row for row in self._ending(kind, meals) if food in self.dishes[row.productId]]
        if bake_for:
            rows = self._to_bake(dish, meals, "크리스마스" in bake_for.label) + rows
            if dish in CAKE:
                meals = [row for row in meals if not PANCAKE_MIX.search(compact(row.name))]
        other = NOT_THIS.get(dish)
        named = [
            row for row in meals
            if len(dish) > 1 and dish in (name := self.dishes[row.productId])
            and not (other and other.search(name))
        ]
        return rows or named

    @staticmethod
    def _bakes(known, said):
        return bool(known and known.baking and ("베이킹" in known.label or re.search(BAKING, said)))

    def _for_situation(self, situation, meals, said, plants_only=False):
        known = find_situation(situation)
        baking = bool(known and known.baking)
        if baking:  # A meal is no answer to "I want something sweet", nor is 닭강정 to 강정.
            meals = [row for row in meals if row.kind == "SWEET"]
        if known and known.sweets:
            meals = [row for row in meals if not one_slice(row)]
        menus = known.menus_for("PREPARED", said) if known else ()
        rows = self._from_menus(menus, meals)
        if self._bakes(known, said):
            christmas = "크리스마스" in known.label
            to_bake = [
                [row for word in menu for row in self._to_bake(word, meals, christmas)]
                for menu in menus
            ]
            to_bake = [row for place in zip_longest(*to_bake) for row in place if row]
            rows = to_bake[:2] + rows + to_bake[2:]  # Leave room for what the situation is known for.
        if not baking:
            automatic = [row for row in meals if row.autoPick or plants_only and row.kind != "SWEET"]
            by_kind = [[row for row in automatic if row.kind == kind] for kind in KINDS]
            rows += [row for place in zip_longest(*by_kind) for row in place if row is not None]
        return rows

    @staticmethod
    def _distinct(rows):
        found = {}
        for row in rows:
            found.setdefault(compact(row.title), row)
        return list(found.values())

    def _lists(self, conditions, campaign, said, only=None):
        """(meals for each requested dish or for the situation, meals of the 기획전)

        Products of the same name are all in them, as the first one may be sold out. `only`: the
        products that can be bought, once Catalog has told.
        """
        meals = [r for r in self._allowed(conditions) if only is None or r.productId in only]
        if WANTS_LIGHT.search(said):
            meals.sort(key=lambda row: not LIGHT.search(compact(row.name)))
        dishes = dict.fromkeys(compact(dish) for dish in conditions["dishes"])
        dishes = [dish for dish in dishes if dish not in ANY_READY_MEAL]
        known, special = find_situation(conditions["situation"]), []
        if dishes:
            bake_for = known if self._bakes(known, said) else None
            return [self._for_dish(dish, meals, bake_for) for dish in dishes], []
        # Few products say that they are vegan, so for a plant diet side dishes count as well.
        plants_only = not PLANT_DIETS.isdisjoint(compact(term) for term in conditions["excludes"])
        if campaign and known and known.label in CAMPAIGN_FITS:
            menus = find_situation(campaign).menus_for("PREPARED")
            special = self._from_menus(menus, meals)
        return [self._for_situation(conditions["situation"], meals, said, plants_only)], special

    @staticmethod
    def _affordable(sets, lists, prices, budget):
        """The sets of meals within the budget, then others with a meal that no card has yet.

        `lists` have every size of a meal, so a smaller one is tried before a set is given up.
        After MAX_TRIES the sets found so far have to do.
        """
        titles = {row.productId: compact(row.title) for rows in lists for row in rows}
        tries = 0

        def title(row):
            return titles[row.productId]

        def fit(lists, used=frozenset(), left=budget):
            """The first set within the budget: one of each list, never two sizes of one meal."""
            nonlocal tries
            if not lists:
                return []
            least = sum(min(prices[row.productId] for row in rest) for rest in lists[1:])
            fits = [row for row in lists[0] if prices[row.productId] + least <= left]
            for row in sorted(fits, key=lambda row: title(row) in used):
                if tries >= MAX_TRIES:
                    return None
                tries += 1
                others = [[other for other in rest if title(other) != title(row)] for rest in lists[1:]]
                if all(others):
                    found = fit(others, used, left - prices[row.productId])
                    if found is not None:
                        return [row, *found]
            return None

        found = (
            fit([[row for row in meals if title(row) == title(chosen)]
                 for chosen, meals in zip(rows, lists, strict=True)])
            for rows in sets
        )
        sets = [rows for rows in found if rows]
        while len(sets) < len(TYPES):
            used = {title(row) for rows in sets for row in rows}
            rows = fit(lists, used)
            if rows is None or used.issuperset(map(title, rows)):
                break
            sets.append(rows)
        return sets

    def _picks(self, conditions, campaign, said, prices, budget=None):
        """At most four different cards. Fewer when fewer meals are left, and never a repeat."""
        sizes, special = self._lists(conditions, campaign, said, prices)
        lists, special = [self._distinct(rows) for rows in sizes], self._distinct(special)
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
            sizes = sizes * size
        if budget and len(sizes) > 1:
            sets = self._affordable(sets, sizes, prices, budget)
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
            avoid_terms=terms, avoid_allergen_codes=by_label, avoid_name_codes=by_name,
            avoid_contained_codes=by_name,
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
        prices = {key: row.selling_price_krw for key, row in facts.items()}
        within = {key: price for key, price in prices.items() if not budget or price <= budget}
        # Over budget is still better than no answer.
        picks = (
            self._picks(conditions, campaign, said, within, budget)
            or self._picks(conditions, campaign, said, prices)
        )
        return picks, facts

    def build(self, product_ids, conditions):
        """The calculation input of a card, or None when the file no longer has or allows its products."""
        meals = [self.by_id.get(key) for key in product_ids]
        if not meals or None in meals or len(self._allowed(conditions, meals)) < len(meals):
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
                "nameCodes": sorted(by_name), "containedCodes": sorted(by_name),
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
