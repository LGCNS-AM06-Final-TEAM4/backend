from uuid import uuid4

URL = "/api/v1/ai-shopping/requests"


def create(c, text):
    return (
        URL
        + "/"
        + c.post(URL, json={"inputType": "TEXT", "utterance": text}).json()["data"]["requestId"]
    )


def test_ownership(shopping):
    c, _ = shopping
    path = create(c, "캠핑")
    assert c.get(path).json()["data"]["utterance"] == "캠핑"
    assert c.get(path, headers={"X-User-Id": "other"}).status_code == 403
    assert c.get(URL + "/" + str(uuid4())).status_code == 404
    assert c.patch(path + "/conditions", json={"utterance": "생일"}).status_code == 400
    assert c.patch(create(c, "두 명") + "/conditions", json={"confirm": True}).status_code == 409


def test_edit(shopping):
    c, _ = shopping
    path = create(c, "캠핑") + "/conditions"
    for count in [0, 21]:
        assert (
            c.patch(path, json={"headcount": count}).json()["error"]["code"]
            == "HEADCOUNT_OUT_OF_RANGE"
        )
    assert c.patch(path, json={"headcount": 20}).status_code == 200
    assert c.patch(path, json={"confirm": True}).status_code == 400
    h = {"Idempotency-Key": str(uuid4())}
    result = c.patch(path, json={"confirm": True}, headers=h).json()
    assert result["data"]["status"] == "CONFIRMED"
    assert c.patch(path, json={"confirm": True}, headers=h).json() == result
    assert c.patch(path, json={"headcount": 3, "confirm": True}, headers=h).status_code == 422
    assert c.patch(path, json={"dishes": ["피자"]}).json()["data"]["status"] == "EXTRACTED"


def test_pref(shopping, monkeypatch):
    c, _ = shopping
    calls = []
    monkeypatch.setattr("app.services.household.defaults", lambda *args: (4, 2))

    def ack(cfg, user, key, count, version):
        calls.append((count, version))
        return version + 1

    monkeypatch.setattr("app.services.household.update_default", ack)
    path = create(c, "집들이 2명") + "/conditions"
    assert c.patch(path, json={"confirm": True}).status_code == 200
    assert not calls
    for save in (True, False):
        h = {"Idempotency-Key": str(uuid4())}
        for _ in range(2):
            assert (
                c.patch(
                    path, json={"saveHeadcountAsDefault": save, "confirm": True}, headers=h
                ).status_code
                == 200
            )
    assert calls == [(2, 2), (None, 3)]


def test_unconfigured_save(shopping):
    c, _ = shopping
    path = create(c, "집들이 2명")
    r = c.patch(
        path + "/conditions",
        json={"saveHeadcountAsDefault": True, "confirm": True},
        headers={"Idempotency-Key": str(uuid4())},
    )
    assert r.status_code == 503 and c.get(path).json()["data"]["status"] == "EXTRACTED"
