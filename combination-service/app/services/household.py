"""Optional preference adapter. URLs remain unset until the internal contract is available."""

import httpx


def defaults(settings, user):
    if not settings.household_read_url:
        return None, None
    try:
        response = httpx.get(settings.household_read_url.format(userId=user), timeout=2)
        response.raise_for_status()
        data = response.json()["data"]
        count = data.get("householdSize")
        if count is None:
            count = {"1": 1, "2": 2, "3": 3, "5": 5, "3~4": 3, "5+": 5}.get(
                str(data.get("householdSizeBand"))
            )
        if type(count) is not int or not 1 <= count <= 20:
            count = None
        return count, data.get("version")
    except (httpx.HTTPError, AttributeError, ValueError, KeyError, TypeError):
        return None, None
