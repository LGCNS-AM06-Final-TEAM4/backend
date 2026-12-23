"""Optional preference adapter. URLs remain unset until the internal contract is available."""

import httpx

from app.api.common import Problem


def defaults(settings, user):
    if not settings.household_read_url or not settings.internal_key:
        return None, None
    try:
        response = httpx.get(
            settings.household_read_url.format(userId=user),
            headers={"X-Internal-Key": settings.internal_key},
            timeout=2,
        )
        response.raise_for_status()
        data = response.json()["data"]
        count = data.get("headcount", data.get("householdSize"))
        if not isinstance(count, int):
            count = {
                "ONE": 1,
                "TWO": 2,
                "THREE_FOUR": 3,
                "FIVE_PLUS": 5,
                "1": 1,
                "2": 2,
                "3": 3,
                "5": 5,
                "3~4": 3,
                "5+": 5,
            }.get(str(count or data.get("householdSizeBand")))
        if type(count) is not int or not 1 <= count <= 20:
            count = None
        return count, data.get("version")
    except (httpx.HTTPError, AttributeError, ValueError, KeyError, TypeError):
        return None, None


def update_default(settings, user, key, count, version):
    if not settings.household_write_url or not settings.internal_key or version is None:
        raise Problem(503, "SAVE_RESULT_UNKNOWN")
    try:
        res = httpx.patch(
            settings.household_write_url.format(userId=user),
            headers={"Idempotency-Key": key, "X-Internal-Key": settings.internal_key},
            json={
                "expectedVersion": version,
                **({"headcount": count} if count is not None else {"useOnboardingDefault": True}),
            },
            timeout=2,
        )
        if res.status_code == 409:
            raise Problem(409, "VERSION_CONFLICT")
        if res.status_code == 422:
            raise Problem(422, "COMMAND_PAYLOAD_MISMATCH")
        res.raise_for_status()
        ack = res.json()
        if ack["success"] is True and ack["data"]["version"] is not None:
            return ack["data"]["version"]
    except (httpx.HTTPError, ValueError, KeyError, TypeError):
        pass
    raise Problem(503, "SAVE_RESULT_UNKNOWN")
