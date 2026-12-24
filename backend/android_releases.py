"""Anonymous Android releases, separate from the authenticated media key space."""
from contextlib import closing
import base64
import json
import logging
import re
import threading
import time
from typing import Literal
from urllib.parse import parse_qs, urlsplit

from botocore.exceptions import ClientError
from fastapi import FastAPI, Request
from fastapi.responses import JSONResponse, RedirectResponse
from pydantic import BaseModel, ConfigDict, Field, model_validator

from .object_storage import S3ObjectStore

BUCKET = "memoverse-media-125647512944-apne1"
REGION = "ap-northeast-1"
HOST = f"{BUCKET}.s3.{REGION}.amazonaws.com"
PREFIX = "deploy/keepsite/android"
ROOT = "/api/android/releases"
SHA = r"[0-9a-f]{64}"
PART = r"(?:0|[1-9][0-9]{0,8})"
VERSION = rf"{PART}\.{PART}\.{PART}"
DOWNLOAD = re.compile(rf"{ROOT}/({SHA})/(keepsite-v{VERSION}-android\.apk)")
MAX_MANIFEST_BYTES = 128 * 1024
log = logging.getLogger(__name__)


class AndroidRelease(BaseModel):
    """Shared publication and read contract. The client derives the URL from these fields."""
    model_config = ConfigDict(extra="forbid", strict=True, frozen=True)
    applicationId: Literal["io.github.youxiangyu.keepsite"]
    versionName: str = Field(pattern=rf"^{VERSION}$")
    versionCode: int = Field(ge=1, le=2_147_483_647)
    artifact: str
    bytes: int = Field(ge=1, le=256 * 1024 * 1024)
    sha256: str = Field(pattern=rf"^{SHA}$")
    certificateSha256: Literal["a13e743fd6754fddbe15c96e602d6bec10c6ba85019ea3c73488df25a802ca04"]
    sourceCommit: str = Field(pattern=r"^[0-9a-f]{40}$")
    notes: str = Field(max_length=20_000)
    minSdk: int = Field(ge=26, le=26)
    apiBaseUrl: Literal["https://keepsite.space"]

    @model_validator(mode="after")
    def validate_identity(self):
        if self.artifact != f"keepsite-v{self.versionName}-android.apk":
            raise ValueError("APK filename and version do not match")
        if "x-amz-" in self.notes.casefold() or any(ord(c) < 32 and c not in "\t\r\n" for c in self.notes):
            raise ValueError("Invalid release notes")
        return self


def public_release_request(request: Request) -> bool:
    """Only canonical paths for the two read routes can skip session initialization."""
    path = request.scope["path"]
    return (request.method in {"GET", "HEAD"} and
            (path == ROOT + "/latest" or DOWNLOAD.fullmatch(path) is not None) and
            request.scope.get("raw_path", path.encode("ascii")) == path.encode("ascii"))


def _client():
    import boto3
    from botocore.config import Config
    return boto3.client("s3", region_name=REGION, endpoint_url=f"https://s3.{REGION}.amazonaws.com",
                        config=Config(signature_version="s3v4", s3={"addressing_style": "virtual"},
                                      connect_timeout=2, read_timeout=3, retries={"total_max_attempts": 1}))


def _unique_fields(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate manifest fields")
    return result


def decode_manifest(raw: bytes) -> AndroidRelease:
    """Validate the exact same bounded UTF-8 document during publication and delivery."""
    if not isinstance(raw, bytes) or not 0 < len(raw) <= MAX_MANIFEST_BYTES:
        raise ValueError("Invalid manifest size")
    return AndroidRelease.model_validate(json.loads(raw.decode("utf-8"), object_pairs_hook=_unique_fields))


def _manifest(client, name: str) -> AndroidRelease:
    response = client.get_object(Bucket=BUCKET, Key=f"{PREFIX}/{name}")
    with closing(response["Body"]) as body:
        length = response["ContentLength"]
        if type(length) is not int or not 0 < length <= MAX_MANIFEST_BYTES:
            raise ValueError("Invalid manifest size")
        raw = body.read(length + 1)
        if len(raw) != length:
            raise ValueError("Incomplete manifest")
    return decode_manifest(raw)


def _check_apk(client, release: AndroidRelease):
    key = f"{PREFIX}/{release.sha256}/{release.artifact}"
    head = client.head_object(Bucket=BUCKET, Key=key, ChecksumMode="ENABLED")
    digest = base64.b64encode(bytes.fromhex(release.sha256)).decode("ascii")
    if (type(head.get("ContentLength")) is not int or head["ContentLength"] != release.bytes or
            head.get("Metadata", {}).get("sha256") != release.sha256 or
            head.get("ChecksumSHA256") != digest or head.get("ChecksumType") not in (None, "FULL_OBJECT")):
        raise ValueError("APK identity mismatch")
    # The immutable SHA path needs only GetObject. Do not request GetObjectVersion.
    return {"Bucket": BUCKET, "Key": key}


def _signed_url(client, params: dict, method: str):
    operation = "head_object" if method == "HEAD" else "get_object"
    url = client.generate_presigned_url(operation, Params=params, ExpiresIn=60, HttpMethod=method)
    parsed = urlsplit(url)
    if (not url.isascii() or any(ord(c) <= 32 or ord(c) == 127 for c in url) or parsed.scheme != "https" or
            parsed.netloc != HOST or parsed.path != "/" + params["Key"] or "#" in url):
        raise ValueError("Invalid S3 download target")
    query = parse_qs(parsed.query, keep_blank_values=True, strict_parsing=True, max_num_fields=12)
    allowed = {"X-Amz-Algorithm", "X-Amz-Credential", "X-Amz-Date", "X-Amz-Expires",
               "X-Amz-SignedHeaders", "X-Amz-Security-Token", "X-Amz-Signature"}
    if (query.keys() - allowed or any(len(items) != 1 or not items[0] for items in query.values()) or
            query.get("X-Amz-Algorithm") != ["AWS4-HMAC-SHA256"] or
            query.get("X-Amz-Expires") != ["60"] or query.get("X-Amz-SignedHeaders") != ["host"] or
            not re.fullmatch(r"\d{8}T\d{6}Z", query["X-Amz-Date"][0]) or
            not re.fullmatch(rf"[A-Za-z0-9_-]+/\d{{8}}/{REGION}/s3/aws4_request", query["X-Amz-Credential"][0]) or
            not re.fullmatch(SHA, query["X-Amz-Signature"][0])):
        raise ValueError("Invalid S3 signature")
    return url


def install_android_releases(app: FastAPI, storage):
    enabled = isinstance(storage, S3ObjectStore) and storage.region == REGION and storage.bucket == BUCKET
    client = cached = None
    expires = 0
    client_lock = threading.Lock()
    latest_lock = threading.Lock()
    latest_slots = threading.BoundedSemaphore(4)
    download_slots = threading.BoundedSemaphore(3)

    def s3():
        nonlocal client
        with client_lock:
            if client is None:
                client = _client()
            return client

    def latest():
        nonlocal cached, expires
        # Coalesce simultaneous checks. Waiters share only a fully validated, fresh result.
        if not latest_lock.acquire(timeout=1.5):
            return _unavailable(503)
        try:
            if cached is None or time.monotonic() >= expires:
                source = s3()
                release = _manifest(source, "latest.json")
                if _manifest(source, release.sha256 + "/manifest.json") != release:
                    raise ValueError("Release records differ")
                _check_apk(source, release)
                cached, expires = release, time.monotonic() + 15
            return JSONResponse(cached.model_dump())
        finally:
            latest_lock.release()

    # Sync endpoints run in FastAPI's worker pool. Keep slow S3 calls away from the event loop.
    @app.api_route(ROOT + "/latest", methods=["GET", "HEAD"])
    @app.api_route(ROOT + "/{sha256}/{artifact}", methods=["GET", "HEAD"])
    def serve(request: Request):
        if not enabled or not public_release_request(request):
            return _unavailable(404)
        match = DOWNLOAD.fullmatch(request.scope["path"])
        # A blocked pointer refresh must not occupy the slots for known APKs.
        slot = latest_slots if match is None else download_slots
        if not slot.acquire(blocking=False):
            return _unavailable(503)
        try:
            if match is None:
                return latest()
            source = s3()
            sha256, artifact = match.groups()
            release = _manifest(source, sha256 + "/manifest.json")
            if (release.sha256, release.artifact) != (sha256, artifact):
                return _unavailable(404)
            params = _check_apk(source, release)
            return RedirectResponse(_signed_url(source, params, request.method), status_code=302,
                                    headers={"Referrer-Policy": "no-referrer", "Cache-Control": "no-store"})
        except ClientError as error:
            # A private bucket may return 403 for a missing key. Do not expose the distinction.
            status = error.response.get("ResponseMetadata", {}).get("HTTPStatusCode")
            return _unavailable(404 if status in (403, 404) else 503)
        except Exception as error:
            # Never return/log raw SDK or validation errors, which may include object data or credentials.
            log.warning("Android release unavailable (%s)", type(error).__name__)
            return _unavailable(503)
        finally:
            slot.release()

    def close():
        if client is not None:
            client.close()

    return close


def _unavailable(status: int):
    return JSONResponse({"detail": "暂时无法读取 Android 版本。"}, status_code=status, headers={"Cache-Control": "no-store"})
