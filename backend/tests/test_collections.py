"""The Web and native clients share an account catalog without owning each other's tickets."""
from contextlib import closing
import json
import zipfile

import pytest
from fastapi.testclient import TestClient

from account_fixtures import ORIGIN, USERS, WRITE_HEADERS, account_snapshot, signed_in
from backend.backups import BackupError, create_account_backup, restore_account_backup
from test_api import create, delete, make_app, upload
from test_backup_restore import restored_app

PATH = "/api/account/collections"


@pytest.fixture
def workspace(tmp_path):
    app = make_app(tmp_path)
    with TestClient(app, base_url=ORIGIN) as web:
        signed_in(web)
        create(web, "one")
        create(web, "two", asset=upload(web, "blue"))
        yield app, web


def sample(client):
    value = client.get(PATH).json()
    value["catalog"] = {
        "starred": ["two", "one"],
        "albums": [{"id": "a", "name": "假期", "ticketIds": ["one"]},
                   {"id": "b", "name": "周末", "ticketIds": ["one", "two"]}],
    }
    return value


def save(client, data):
    response = client.put(PATH, headers=WRITE_HEADERS, json=data)
    assert response.status_code == 200, response.text
    return response.json()


def remove_tickets(client, batch, **conditions):
    body = {"operationId": "remove-selection", **conditions}
    if batch:
        body.update(ticketIds=["one", "two"], expectedVersions={"one": 1, "two": 1})
        return client.post("/api/tickets/batch-delete", headers=WRITE_HEADERS, json=body)
    return client.request("DELETE", "/api/tickets/one", headers=WRITE_HEADERS, json={**body, "expectedVersion": 1})


def test_favorites_are_independent_of_album_and_safe_across_devices(workspace):
    app, web = workspace
    before = web.get("/api/sync/snapshot").json()
    posted = sample(web)
    first = save(web, posted)
    assert first["version"] != "empty" and save(web, posted) == first
    assert "catalog" not in web.get(PATH, params={"known": first["version"]}).json()
    with closing(TestClient(app, base_url=ORIGIN)) as native:
        signed_in(native)
        assert native.get(PATH).json() == first
        first["catalog"]["albums"].pop()
        headers = {**WRITE_HEADERS, "X-Keepsite-Client": "android"}
        response = native.put(PATH, headers=headers, json=first)
        assert response.is_success
        assert response.json()["catalog"]["starred"] == ["two", "one"]
        assert web.get(PATH).json() == response.json()
        assert web.put(PATH, headers=WRITE_HEADERS, json=posted).status_code == 412
    after = web.get("/api/sync/snapshot").json()
    assert before["cursor"] == after["cursor"] and before["tickets"] == after["tickets"]
    assert delete(web, "one").is_success
    assert web.get(PATH).json()["catalog"] == {"starred": ["two"], "albums": [{"id": "a", "name": "假期", "ticketIds": []}]}


def test_catalog_never_grants_access_to_another_owner_or_a_deleted_ticket(workspace):
    _, web = workspace
    first = save(web, sample(web))
    assert web.put(PATH, json=first).status_code in (401, 403)
    signed_in(web, "bob")
    bob = web.get(PATH).json()
    assert bob["catalog"] == {"starred": [], "albums": []}
    assert web.put(PATH, headers=WRITE_HEADERS, json=first).status_code == 403
    bob["catalog"]["starred"] = ["one"]
    assert web.put(PATH, headers=WRITE_HEADERS, json=bob).status_code == 404
    signed_in(web, "alice")
    assert delete(web, "two").is_success
    current = web.get(PATH).json()
    first["version"] = current["version"]
    assert web.put(PATH, headers=WRITE_HEADERS, json=first).status_code == 404
    assert web.get(PATH).json() == current


def test_batch_removal_only_touches_members_when_every_version_matches(workspace):
    _, web = workspace
    original = save(web, sample(web))
    body = {"operationId": "delete-all", "ticketIds": ["one", "two"], "expectedVersions": {"one": 1, "two": 9}}
    assert web.post("/api/tickets/batch-delete", headers=WRITE_HEADERS, json=body).status_code == 412
    assert web.get(PATH).json() == original
    body["expectedVersions"]["two"] = 1
    assert web.post("/api/tickets/batch-delete", headers=WRITE_HEADERS, json=body).is_success
    result = web.get(PATH).json()
    assert result["version"] != original["version"]
    assert result["catalog"]["starred"] == []
    assert [a["ticketIds"] for a in result["catalog"]["albums"]] == [[], []]


@pytest.mark.parametrize("batch", [False, True], ids=["single", "batch"])
@pytest.mark.parametrize("source", ["starred", "album"])
def test_delete_checks_collection_before_writing_but_after_operation_replay(workspace, batch, source):
    app, web = workspace
    original = save(web, sample(web))
    before = account_snapshot(web)
    with closing(TestClient(app, base_url=ORIGIN)) as native:
        signed_in(native)
        data = native.get(PATH).json()
        catalog = data["catalog"]
        members = catalog["starred"] if source == "starred" else catalog["albums"][1]["ticketIds"]
        members.remove("two" if batch else "one")
        changed = save(native, data)

    stale = remove_tickets(web, batch, expectedCollectionVersion=original["version"])
    assert stale.status_code == 412 and "重新确认删除" in stale.json()["detail"]
    assert account_snapshot(web) == before
    assert web.get(PATH).json() == changed
    assert web.get("/api/operations/remove-selection").json()["applied"] is False

    # Restoring the same membership still requires the new generation and a fresh confirmation.
    restored = save(web, sample(web))
    assert restored["version"] != original["version"]
    assert remove_tickets(web, batch, expectedCollectionVersion=original["version"]).status_code == 412
    confirmed = {"expectedCollectionVersion": restored["version"]}
    receipt = remove_tickets(web, batch, **confirmed)
    assert receipt.status_code == 200
    after = account_snapshot(web)
    assert [ticket["id"] for ticket in after["tickets"]] == ([] if batch else ["two"])
    assert after["cursor"] == before["cursor"] + (2 if batch else 1)
    cleaned = web.get(PATH).json()
    assert cleaned["version"] != restored["version"]
    assert remove_tickets(web, batch, **confirmed).json() == receipt.json()
    assert remove_tickets(web, batch, expectedCollectionVersion=cleaned["version"]).status_code == 409
    assert account_snapshot(web) == after and web.get(PATH).json() == cleaned


@pytest.mark.parametrize("batch", [False, True], ids=["single", "batch"])
def test_collection_delete_guard_is_owner_scoped_and_optional(workspace, batch):
    _, web = workspace
    alice = save(web, sample(web))
    before = account_snapshot(web)
    signed_in(web, "bob")
    create(web, "one")
    create(web, "two")
    bob = save(web, sample(web))
    bob_before = account_snapshot(web)
    assert remove_tickets(web, batch, expectedCollectionVersion="bad id").status_code == 422
    assert remove_tickets(web, batch, expectedCollectionVersion=alice["version"]).status_code == 412
    assert account_snapshot(web) == bob_before and web.get(PATH).json() == bob
    assert remove_tickets(web, batch).status_code == 200
    signed_in(web, "alice")
    assert account_snapshot(web) == before and web.get(PATH).json() == alice
    assert remove_tickets(web, batch, expectedCollectionVersion=alice["version"]).status_code == 200


def test_catalog_size_limit_cannot_overwrite_existing_collections(workspace, monkeypatch):
    from backend.services import collections
    _, web = workspace
    saved = save(web, sample(web))
    data = web.get(PATH).json()
    data["catalog"]["albums"][0]["name"] = "更多收藏"
    monkeypatch.setattr(collections, "MAX_CATALOG_BYTES", 32)
    assert web.put(PATH, headers=WRITE_HEADERS, json=data).status_code == 413
    assert web.get(PATH).json() == saved


@pytest.mark.parametrize("field,value", [
    ("starred", ["one", "one"]), ("starred", ["../one"]), ("starred", [""]),
    ("albums", [{"id": "a", "name": "  ", "ticketIds": []}]),
    ("albums", [{"id": "a", "name": "历史", "ticketIds": ["one", "one"]}]),
    ("albums", [{"id": "a", "name": "相册", "ticketIds": []}, {"id": "b", "name": "相册", "ticketIds": []}]),
    ("albums", [{"id": "a", "name": "x" * 41, "ticketIds": []}]),
])
def test_invalid_catalog_is_atomic(workspace, field, value):
    _, web = workspace
    data = sample(web)
    data["catalog"][field] = value
    assert web.put(PATH, headers=WRITE_HEADERS, json=data).status_code == 422
    assert web.get(PATH).json()["version"] == "empty"


def test_catalog_backup_validates_membership_and_restores_order(workspace, tmp_path):
    app, web = workspace
    original = save(web, sample(web))
    owner = USERS["alice"]["id"]
    archive = create_account_backup(app.state.store, owner)
    dest = tmp_path / "restored"
    restore_account_backup(archive, dest, user_id=owner)
    with TestClient(restored_app(dest), base_url=ORIGIN) as client:
        signed_in(client)
        restored = client.get(PATH).json()
        assert restored["catalog"] == original["catalog"] and restored["version"] != original["version"]
    malicious = tmp_path / "bad.zip"
    with zipfile.ZipFile(archive) as src, zipfile.ZipFile(malicious, "w") as target:
        for name in src.namelist():
            content = src.read(name)
            if name == "manifest.json":
                manifest = json.loads(content)
                manifest["collections"]["albums"][0]["ticketIds"].append("other-person")
                content = json.dumps(manifest).encode()
            target.writestr(name, content)
    with pytest.raises(BackupError):
        restore_account_backup(malicious, tmp_path / "invalid", user_id=owner)
