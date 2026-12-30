"""How to buy an ingredient whose recipe amount cannot be compared with a package.

ONE_SALES_UNIT is the service policy: compute when possible, otherwise buy one package and mark
the item doseVerified=false. A known amount is never dropped, and a missing package size is an
error under every policy. The others are the alternatives compared before that decision. They
stay selectable for experiments; docs/quantity-policy.md has the results and how to switch.
"""

# Recipe line tags, written when the private recipe data is built.
CONTAINER = "CONTAINER"  # seasoning or stock bought as one container under every policy
SUPPORT = "SUPPORT"  # on the hand-written list of minor ingredients
CORE = "CORE"  # meat or seafood, or named in the dish title
ESTIMATED = "ESTIMATED"  # amount converted with an average weight, e.g. one onion = 200 g

DEFAULT_POLICY = "ONE_SALES_UNIT"
_ONE_UNIT_ALLOWED = {
    "ONE_SALES_UNIT": lambda tags: True,
    "CALCULATED_ONLY": lambda tags: False,
    "SUPPORT_LIST": lambda tags: SUPPORT in tags,
    "CORE_CALCULATED": lambda tags: CORE not in tags,
}
POLICIES = tuple(_ONE_UNIT_ALLOWED)


def pantry_eligible(tags):
    """Whether owning the ingredient means not buying it. The pantry holds seasonings only; this keeps
    a wrong ID there from ever removing the meat or the vegetable the dish is named after."""
    return CONTAINER in tags or CORE not in tags


def one_unit_allowed(policy, tags):
    return CONTAINER in tags or _ONE_UNIT_ALLOWED[policy](tags)
