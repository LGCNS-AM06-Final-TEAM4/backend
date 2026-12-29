"""Internal Preference API. Use the profile version as an opaque concurrency token."""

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
        data = response.json()
        size = data.get("onboarding", {}).get("answers", {}).get("householdSize")
        count = {"ONE": 1, "TWO": 2, "THREE_FOUR": 3, "FIVE_PLUS": 5}.get(size, size)
        if type(count) is not int or not 1 <= count <= 20:
            count = None
        return count, response.headers.get("Preference-Profile-Version") or None
    except (httpx.HTTPError, AttributeError, ValueError, KeyError, TypeError):
        return None, None


def current_version(settings, user):
    if not settings.household_write_url or not settings.internal_key:
        raise Problem(503, "SAVE_RESULT_UNKNOWN")
    _, version = defaults(settings, user)
    if version is None:
        raise Problem(503, "SAVE_RESULT_UNKNOWN")
    return version


def update_default(settings, user, key, count, version):
    if not settings.household_write_url or not settings.internal_key:
        raise Problem(503, "SAVE_RESULT_UNKNOWN")
    # Creation may have succeeded during a Preference outage. Keep any existing token.
    if version is None:
        version = current_version(settings, user)
    try:
        res = httpx.patch(
            settings.household_write_url.format(userId=user),
            headers={
                "Idempotency-Key": key,
                "X-Internal-Key": settings.internal_key,
                "If-Preference-Profile-Version": str(version),
            },
            json={"headcount": count} if count is not None else {"useOnboardingDefault": True},
            timeout=2,
        )
        if res.status_code in (409, 412):
            raise Problem(409, "VERSION_CONFLICT")
        if res.status_code == 422:
            raise Problem(422, "COMMAND_PAYLOAD_MISMATCH")
        res.raise_for_status()
        if res.status_code in (200, 204):
            if res.content and res.json().get("success") is False:
                raise Problem(503, "SAVE_RESULT_UNKNOWN")
            if new_version := res.headers.get("Preference-Profile-Version"):
                return new_version
    except (httpx.HTTPError, AttributeError, ValueError, KeyError, TypeError):
        pass
    raise Problem(503, "SAVE_RESULT_UNKNOWN")
