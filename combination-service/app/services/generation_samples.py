"""Fictional recipes and products for running generation locally without Catalog.

Used only when GENERATION_SAMPLE_DATA is enabled. Prices and allergens are not real.
"""

import json
from functools import lru_cache
from pathlib import Path

from pydantic import ValidationError

from app.core.config import Settings, get_settings
from app.schemas.combination_detail import CurrentProduct
from app.services.combination_catalog import SampleCandidateProvider
from app.services.combination_editor import CombinationError
from app.services.combination_products import extract_review_warning_state

# Shared by unrelated foods ("돼지고기" and "소고기", "생크림" and "아이스크림"): exact match only.
GENERIC_WORDS = frozenset({"고기", "크림"})
SAMPLE_PATH = Path(__file__).parents[1] / "sample_data/generation.json"


def _compact(text):
    return "".join(text.split())


class SampleGenerationData:
    def __init__(self, source):
        self.version = source["catalogVersion"]
        self.base_servings = source["baseServings"]
        self.defaults = source["cardDefaults"]
        self.recipes = source["recipes"]
        self.products = {}  # productId -> product
        self.lines = {}  # ingredient or ready-meal code -> recipe line facts
        for code, row in source["ingredients"].items():
            self._add(code, row["name"], row["pack"], row["unit"], row["price"], row["terms"])
        for dish, recipe in self.recipes.items():
            # A ready meal keeps every ingredient name and allergen: none can be taken out.
            contents = {
                term
                for code in recipe["uses"]
                for term in (self.lines[code]["name"], *self.lines[code]["terms"])
            }
            self._add(
                "READY-" + recipe["id"], f"{dish} 간편식", "1", "ea", recipe["readyPrice"], contents
            )

    def _add(self, code, name, pack, unit, price, terms):
        semantic_id, product_id = "SEM-SAMPLE-" + code, "SAMPLE-" + code
        self.lines[code] = {
            "name": name, "unit": unit, "semanticId": semantic_id, "productId": product_id,
            "terms": tuple(terms),
        }
        self.products[product_id] = {
            "name": f"[샘플] {name}", "price": price, "semanticId": semantic_id,
            "package": {
                "semanticId": semantic_id, "quantity": pack, "unit": unit, "verified": True,
            },
        }

    def _blocked(self, code, terms):
        line = self.lines[code]
        words = [_compact(word) for word in (line["name"], *line["terms"])]
        # "양송이버섯" also blocks "버섯", but "파" must not block "양파" or "파스타면".
        return any(
            term == word
            or (len(word) > 1 and word not in GENERIC_WORDS and term.endswith(word))
            for term in terms for word in words
        )

    def _uses(self, dish, mode, terms):
        """Ingredient codes and amounts left after exclusions, or None if the dish cannot be made."""
        recipe = self.recipes.get(dish)
        if recipe is None or any(_compact(tag) in terms for tag in recipe["tags"]):
            return None
        # "찌개" excludes every stew, but "크림파스타" does not exclude plain "파스타".
        if any(dish.endswith(term) for term in terms):
            return None
        if mode == "PREPARED":
            code = "READY-" + recipe["id"]
            return None if self._blocked(code, terms) else {code: "1"}
        # The first ingredient defines the dish, e.g. there is no fried chicken without chicken.
        if self._blocked(next(iter(recipe["uses"])), terms):
            return None
        return {
            code: amount for code, amount in recipe["uses"].items()
            if not self._blocked(code, terms)
        }

    def build(self, card, conditions, mode):
        terms = {
            _compact(term) for term in (*conditions["excludes"], *conditions["allergens"])
        }
        dishes = list(dict.fromkeys(conditions["dishes"]))
        if dishes:
            selected = {dish: self._uses(dish, mode, terms) for dish in dishes}
            # Never silently drop or replace a dish the user asked for.
            if any(uses is None for uses in selected.values()):
                return None
        else:
            for dish in (self.defaults[card.type], *self.recipes):
                if uses := self._uses(dish, mode, terms):
                    selected = {dish: uses}
                    break
            else:
                return None
        ingredients, packages = [], {}
        for dish, uses in selected.items():
            for code, amount in uses.items():
                line = self.lines[code]
                ingredients.append({
                    "lineId": f"{self.recipes[dish]['id']}:{code}", "name": line["name"],
                    "semanticId": line["semanticId"], "quantity": amount, "unit": line["unit"],
                    "pantryEligible": False,
                })
                packages[line["productId"]] = self.products[line["productId"]]["package"]
        return {
            "catalogVersion": self.version,
            "recipeNames": list(selected),
            "recipe": {
                "recipeId": "SAMPLE:" + "+".join(self.recipes[dish]["id"] for dish in selected),
                "baseServings": self.base_servings,
                "ingredients": ingredients,
            },
            "packageSpecs": packages,
            "lineRoles": {row["lineId"]: "MAIN" for row in ingredients},
        }

    def responses(self):
        return {
            product["semanticId"]: {"httpStatus": 200, "body": {
                "success": True, "error": None, "data": {"items": [{
                    "productId": product_id, "name": product["name"],
                    "semanticId": product["semanticId"], "ingredients": [],
                    "price": product["price"], "discountPrice": product["price"],
                    "saleStatus": "ON_SALE", "soldOut": False,
                    "catalogVersion": self.version, "sourceRevision": "1",
                }]},
            }}
            for product_id, product in self.products.items()
        }


@lru_cache
def sample_data() -> SampleGenerationData:
    return SampleGenerationData(json.loads(SAMPLE_PATH.read_text(encoding="utf-8")))


def create_candidates(settings: Settings | None = None):
    """--candidate-factory target for the local generation worker.

    Refuses to start when sample data is off, so it cannot claim and fail real jobs.
    """
    if not (settings or get_settings()).generation_sample_data:
        raise RuntimeError("Sample generation worker requires GENERATION_SAMPLE_DATA=true")
    return SampleCandidateProvider(sample_data().responses())


class SampleProducts:
    """CMB-011 product lookup: sample IDs are answered here, everything else by Catalog."""

    def __init__(self, catalog):
        self.catalog = catalog

    @property
    def client(self):
        return self.catalog.client

    @property
    def internal_key(self):
        return self.catalog.internal_key

    async def current(self, context, owner, reviews):
        samples = sample_data().products
        reviewed = {(row["productId"], row["skuId"]): row for row in reviews}
        if any((item.productId, item.skuId) not in reviewed for item in context.items):
            raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE")
        real = [item for item in context.items if item.productId not in samples]
        found = {}
        if real:
            rows = await self.catalog.current(
                context.model_copy(update={"items": real}), owner, reviews
            )
            found = {(row.productId, row.skuId): row for row in rows}
        products = []
        for item in context.items:
            if item.productId not in samples:
                products.append(found[(item.productId, item.skuId)])
                continue
            review = reviewed[(item.productId, item.skuId)]
            try:
                warnings, allergy_names = extract_review_warning_state(review)
                products.append(
                    CurrentProduct(
                        productId=item.productId,
                        skuId=item.skuId,
                        name=samples[item.productId]["name"],
                        imageUrl=None,
                        price=samples[item.productId]["price"],
                        discountPrice=samples[item.productId]["price"],
                        saleStatus="ON_SALE",
                        soldOut=False,
                        warnings=warnings,
                        allergyNames=allergy_names,
                        allergyChecked=review["allergyChecked"],
                    )
                )
            except (ValidationError, ValueError, TypeError, KeyError):
                raise CombinationError(503, "CURRENT_PRODUCT_UNAVAILABLE") from None
        return products
