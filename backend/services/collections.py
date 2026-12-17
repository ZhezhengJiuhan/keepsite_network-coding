"""Private, ordered stars and named albums. A catalog holds ticket IDs only."""
import json
import uuid

from pydantic import Field, model_validator

from ..contracts import Identifier, Model
from ..store import StoreError, encode

MAX_CATALOG_BYTES = 768 * 1024


class Album(Model):
    id: Identifier
    name: str = Field(min_length=1, max_length=40, pattern=r"^[^\x00-\x1f\x7f]+$")
    ticketIds: list[Identifier]


class Catalog(Model):
    starred: list[Identifier]
    albums: list[Album]

    @model_validator(mode="after")
    def unique_entries(self):
        for entries in (self.starred, [a.id for a in self.albums], [a.name.casefold() for a in self.albums],
                        *(a.ticketIds for a in self.albums)):
            if len(entries) != len(set(entries)):
                raise ValueError("收藏夹或票根重复。")
        return self

    def identifiers(self):
        return set(self.starred).union(*(album.ticketIds for album in self.albums))


class Update(Model):
    userId: str = Field(min_length=1, max_length=512)
    version: Identifier
    catalog: Catalog


def read(db, user_id, known=None):
    row = db.execute("""SELECT version,CASE WHEN version=? THEN NULL ELSE catalog END AS catalog
                        FROM ticket_collections WHERE user_id=?""", (known, user_id)).fetchone()
    version = row["version"] if row else "empty"
    result = {"userId": user_id, "version": version}
    if known != version:
        result["catalog"] = json.loads(row["catalog"]) if row else {"starred": [], "albums": []}
    return result


def write(db, user_id, catalog):
    # A new generation also prevents stale writes after an account backup is restored.
    version = uuid.uuid4().hex
    db.execute("""INSERT INTO ticket_collections VALUES (?,?,?) ON CONFLICT(user_id)
                  DO UPDATE SET version=excluded.version,catalog=excluded.catalog""", (user_id, version, encode(catalog)))
    return {"userId": user_id, "version": version, "catalog": catalog}


def replace(db, user_id, body):
    if user_id != body.userId:
        raise StoreError(403, "账号已更换，请重新打开票夹。")
    current = read(db, user_id)
    catalog = body.catalog.model_dump()
    if len(encode(catalog).encode()) > MAX_CATALOG_BYTES:
        raise StoreError(413, "收藏目录已满，请先移除不需要的收藏关联或缩短收藏夹名称。")
    if current["catalog"] == catalog:
        return current
    if current["version"] != body.version:
        raise StoreError(412, "收藏已在其他设备更新，请核对后再试。")
    ids = body.catalog.identifiers()
    if ids:
        for (ticket_id,) in db.execute("SELECT id FROM tickets WHERE user_id=? AND deleted_at IS NULL", (user_id,)):
            ids.discard(ticket_id)
            if not ids:
                break
        if ids:
            raise StoreError(404, "有电影票已移除或不可用，请刷新票夹。")
    return write(db, user_id, catalog)


def forget_tickets(db, user_id, removed):
    catalog = read(db, user_id)["catalog"]
    changed = False
    for items in (catalog["starred"], *(album["ticketIds"] for album in catalog["albums"])):
        if not removed.isdisjoint(items):
            items[:] = [ticket_id for ticket_id in items if ticket_id not in removed]
            changed = True
    if changed:
        write(db, user_id, catalog)
