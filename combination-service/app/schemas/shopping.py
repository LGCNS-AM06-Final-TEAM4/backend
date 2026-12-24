from datetime import date as Date
from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, model_validator

Term = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=120)]
Terms = Annotated[list[Term], Field(max_length=40)]
Mode = Literal["COOK", "PREPARED"]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)


class ShoppingInput(Strict):
    inputType: Literal["TEXT", "VOICE"]
    utterance: str = Field(min_length=1, max_length=2000, pattern=r"\S")
    cookMode: Mode = "COOK"


class Budget(Strict):
    type: Literal["UNDER_20000", "UNDER_30000", "UNDER_50000", "CUSTOM", "ANY"] = "ANY"
    amountKrw: int | None = Field(default=None, gt=0, le=2147483647)

    @model_validator(mode="after")
    def normalize(self):
        if self.type.startswith("UNDER_"):
            expected = int(self.type.split("_")[1])
            if self.amountKrw not in (None, expected):
                raise ValueError("inconsistent budget")
            self.amountKrw = expected
        elif (self.type == "ANY") != (self.amountKrw is None):
            raise ValueError("invalid amount")
        return self


class Editable(Strict):
    headcount: int | None = None
    date: Date | None = Field(default=None, strict=False)
    timeOfDay: Literal["MORNING", "LUNCH", "DINNER", "NIGHT", "ANY"] = "ANY"
    place: Term | None = None
    budget: Budget = Field(default_factory=Budget)
    dishes: Terms = Field(default_factory=list)
    excludes: Terms = Field(default_factory=list)
    allergens: Terms = Field(default_factory=list)
    cookingTime: Literal["ANY", "WITHIN_30M", "WITHIN_1H"] = "ANY"


class Conditions(Editable):
    situation: Term | None = None
    situationCode: str | None = None


class Change(Editable):
    confirm: bool = False
    saveHeadcountAsDefault: bool = False
