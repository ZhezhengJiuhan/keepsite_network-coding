"""The APK mirror is public. All S3 reads are in memory; signing uses synthetic credentials."""
import asyncio
from concurrent.futures import ThreadPoolExecutor, wait
import hashlib
import io
import json
from threading import Event
from urllib.parse import parse_qs, urlsplit

import boto3
from botocore.exceptions import EndpointConnectionError
from fastapi.testclient import TestClient
import pytest

from backend import android_releases as releases
from backend.app import create_app
from backend.auth import AuthConfig
from backend.object_storage import LocalObjectStore, S3ObjectStore, StorageError, object_key
from backend.shared_state import RedisSharedState
from test_object_storage import FakeS3Client

LATEST = "/api/android/releases/latest"
APK = b"test android package"
SHA = hashlib.sha256(APK).hexdigest()
RECORD = {
    "applicationId": "io.github.youxiangyu.keepsite", "versionName": "0.2.3", "versionCode": 9,
    "artifact": "keepsite-v0.2.3-android.apk", "bytes": len(APK), "sha256": SHA,
    "certificateSha256": "a13e743fd6754fddbe15c96e602d6bec10c6ba85019ea3c73488df25a802ca04",
    "sourceCommit": "a" * 40, "notes": "收藏与回顾\n支持多端共享", "minSdk": 26, "apiBaseUrl": "https://keepsite.space",
}
DOWNLOAD = f"/api/android/releases/{SHA}/{RECORD['artifact']}"
LATEST_KEY = releases.PREFIX + "/latest.json"
MANIFEST = f"{releases.PREFIX}/{SHA}/manifest.json"
PACKAGE = f"{releases.PREFIX}/{SHA}/{RECORD['artifact']}"


class Mirror(FakeS3Client):
    def __init__(self, sdk):
        super().__init__()
        self.sdk = sdk
        self.closed = False
        self.calls = []
        self.objects[LATEST_KEY] = self.objects[MANIFEST] = (json.dumps(RECORD).encode(), {})
        self.objects[PACKAGE] = (APK, {"sha256": SHA})

    def get_object(self, *, Bucket, Key):
        with pytest.raises(RuntimeError):
            asyncio.get_running_loop()
        assert Bucket == releases.BUCKET
        self.calls.append(("read", Key))
        return super().get_object(Bucket=Bucket, Key=Key)

    def head_object(self, *, Bucket, Key, ChecksumMode):
        assert Bucket == releases.BUCKET
        self.calls.append(("head", Key))
        return super().head_object(Bucket=Bucket, Key=Key, ChecksumMode=ChecksumMode)

    def generate_presigned_url(self, operation, *, Params, ExpiresIn, HttpMethod):
        assert Params == {"Bucket": releases.BUCKET, "Key": PACKAGE}
        assert operation == ("head_object" if HttpMethod == "HEAD" else "get_object")
        self.calls.append((HttpMethod, Params["Key"]))
        return self.sdk.generate_presigned_url(operation, Params=Params, ExpiresIn=ExpiresIn, HttpMethod=HttpMethod)

    def close(self):
        self.closed = True


@pytest.fixture
def mirror(tmp_path, monkeypatch):
    original = boto3.client
    monkeypatch.setattr(boto3, "client", lambda *args, **kwargs: original(
        *args, **kwargs, aws_access_key_id="synthetic-access", aws_secret_access_key="synthetic-secret",
        aws_session_token="synthetic-token"))
    sdk = releases._client()
    fake = Mirror(sdk)
    monkeypatch.setattr(releases, "_client", lambda: fake)
    monkeypatch.setattr(AuthConfig, "from_env", lambda: None)
    store = S3ObjectStore(releases.BUCKET, releases.REGION, client=fake)
    try:
        app = create_app(tmp_path, object_store=store, shared_state=RedisSharedState(),
                         run_recovery=False, run_processing=False)
        with TestClient(app, base_url="https://keepsite.space", follow_redirects=False) as web:
            yield web, fake
        if fake.calls:
            assert fake.closed
        assert all(reader.closed for reader in fake.readers)
    finally:
        sdk.close()


def test_public_latest_verifies_both_records_and_apk_and_caches_only_success(mirror, monkeypatch):
    web, fake = mirror
    clock = [100]
    monkeypatch.setattr(releases, "time", type("Clock", (), {"monotonic": lambda: clock[0]}))
    response = web.get(LATEST)
    assert response.status_code == 200 and response.json() == RECORD
    assert web.head(LATEST).status_code == 200
    assert fake.calls == [("read", LATEST_KEY), ("read", MANIFEST), ("head", PACKAGE)]
    clock[0] += 16
    fake.objects.pop(LATEST_KEY)
    assert web.get(LATEST).status_code == 404
    fake.objects[LATEST_KEY] = fake.objects[MANIFEST]
    assert web.get(LATEST).json() == RECORD


def test_concurrent_latest_requests_share_one_complete_read(mirror, monkeypatch):
    web, fake = mirror
    started, waiting, resume = Event(), Event(), Event()
    read = fake.get_object
    public = releases.public_release_request

    def hold_first(**params):
        if params["Key"] == LATEST_KEY:
            started.set()
            if not resume.wait(10):
                pytest.fail("Latest reader was not released")
        return read(**params)

    def observe_second(request):
        if started.is_set() and request.scope["path"] == LATEST:
            waiting.set()
        return public(request)

    monkeypatch.setattr(fake, "get_object", hold_first)
    monkeypatch.setattr(releases, "public_release_request", observe_second)
    with ThreadPoolExecutor(max_workers=2) as pool:
        first = pool.submit(web.get, LATEST)
        try:
            assert started.wait(3)
            second = pool.submit(web.get, LATEST)
            assert waiting.wait(3)
            assert not wait([second], timeout=0.1).done
        finally:
            resume.set()
        for request in (first, second):
            response = request.result(timeout=3)
            assert response.status_code == 200 and response.json() == RECORD
    assert fake.calls == [("read", LATEST_KEY), ("read", MANIFEST), ("head", PACKAGE)]


def test_stalled_latest_does_not_block_same_sha_download_and_retries_after_failure(mirror, monkeypatch):
    web, fake = mirror
    started, resume = Event(), Event()
    read = fake.get_object

    def stall_pointer(**params):
        if params["Key"] == LATEST_KEY and not resume.is_set():
            started.set()
            if not resume.wait(10):
                pytest.fail("Blocked pointer read was not released")
            raise EndpointConnectionError(endpoint_url="https://fixture.invalid")
        return read(**params)

    monkeypatch.setattr(fake, "get_object", stall_pointer)
    with ThreadPoolExecutor(max_workers=6) as pool:
        first = pool.submit(web.get, LATEST)
        try:
            assert started.wait(3)
            duplicates = [pool.submit(web.get, LATEST) for _ in range(4)]
            download = pool.submit(web.get, DOWNLOAD).result(timeout=3)
            assert download.status_code == 302 and not first.done()
            assert urlsplit(download.headers["location"]).path == "/" + PACKAGE
            assert all(request.result(timeout=3).status_code == 503 for request in duplicates)
        finally:
            resume.set()
        assert first.result(timeout=3).status_code == 503
    assert web.get(LATEST).json() == RECORD
    assert web.get(DOWNLOAD).status_code == 302


@pytest.mark.parametrize("method", ["GET", "HEAD"])
def test_immutable_download_uses_only_exact_apk_and_short_tokyo_signature(mirror, method):
    web, fake = mirror
    fake.objects.pop(LATEST_KEY)  # Previous SHA links are independent of the moving pointer.
    response = web.request(method, DOWNLOAD)
    assert response.status_code == 302 and not response.content
    assert "no-store" in response.headers["cache-control"]
    assert response.headers["referrer-policy"] == "no-referrer"
    url = urlsplit(response.headers["location"])
    assert url.scheme == "https" and url.netloc == releases.HOST and url.path == "/" + PACKAGE
    query = parse_qs(url.query)
    assert query["X-Amz-Algorithm"] == ["AWS4-HMAC-SHA256"] and query["X-Amz-Expires"] == ["60"]
    assert query["X-Amz-Security-Token"] == ["synthetic-token"] and "versionId" not in query
    assert fake.calls == [("read", MANIFEST), ("head", PACKAGE), (method, PACKAGE)]


def test_only_canonical_android_reads_skip_authentication(mirror):
    web, fake = mirror
    for path in (LATEST + "/", LATEST + ".json", LATEST.replace("latest", "%6Catest"),
                 DOWNLOAD.replace(SHA, SHA.upper()), DOWNLOAD.replace("0.2.3", "00.2.3"),
                 DOWNLOAD.replace("0.2.3", "0.2.3-rc1"), DOWNLOAD + "/other", DOWNLOAD.replace(".apk", ".apk%2Ffoo"),
                 f"{releases.ROOT}/{SHA}/manifest.json", "/api/android/releases", "/api/account/collections",
                 "/api/backup", "/api/media/" + SHA, "/api/media/" + SHA + "/download"):
        assert web.get(path).status_code == 401, path
    for method in ("POST", "PUT", "PATCH", "DELETE", "OPTIONS"):
        assert web.request(method, LATEST).status_code == 401
        assert web.request(method, DOWNLOAD).status_code == 401
    assert fake.calls == []
    with pytest.raises(StorageError):
        object_key(PACKAGE)


def test_wrong_bucket_region_and_local_store_never_use_the_mirror(tmp_path, monkeypatch):
    from fastapi import FastAPI
    monkeypatch.setattr(releases, "_client", lambda: pytest.fail("must not initialize S3"))
    for storage in (LocalObjectStore(tmp_path), S3ObjectStore("other", releases.REGION, client=FakeS3Client()),
                    S3ObjectStore(releases.BUCKET, "other", client=FakeS3Client())):
        app = FastAPI()
        releases.install_android_releases(app, storage)
        with TestClient(app, follow_redirects=False) as web:
            assert web.get(LATEST).status_code == web.get(DOWNLOAD).status_code == 404


@pytest.mark.parametrize("changes", [
    {"applicationId": "example.other"}, {"versionName": "1.2.3"}, {"versionCode": True}, {"versionCode": 0},
    {"versionCode": 2**31}, {"versionCode": "9"}, {"bytes": 0}, {"bytes": 256 * 1024 * 1024 + 1},
    {"artifact": "../media/original.apk"}, {"artifact": "https://other.invalid/apk"}, {"sha256": SHA.upper()},
    {"certificateSha256": "0" * 64}, {"sourceCommit": "not-a-commit"}, {"apiBaseUrl": "http://keepsite.space"},
    {"notes": "a" * 20_001}, {"notes": "更新说明 https://fixture.invalid/?x-AmZ-Signature=temporary"},
    {"minSdk": 26.0}, {"minSdk": 25}, {"extra": "forbidden"},
    {"versionName": "01.2.3", "artifact": "keepsite-v01.2.3-android.apk"},
])
def test_manifest_validation_is_strict(changes):
    with pytest.raises(ValueError):
        releases.AndroidRelease.model_validate({**RECORD, **changes})


def test_publication_and_download_share_bounded_duplicate_free_utf8():
    raw = json.dumps(RECORD, ensure_ascii=False).encode("utf-8")
    assert releases.decode_manifest(raw).model_dump() == RECORD
    for invalid in (b"", b"\xff", b'{"bytes":3,' + raw[1:], raw.ljust(releases.MAX_MANIFEST_BYTES + 1)):
        with pytest.raises(ValueError):
            releases.decode_manifest(invalid)


def test_release_record_must_match_hash_filename_and_latest(mirror):
    web, fake = mirror
    fake.objects[MANIFEST] = (json.dumps({**RECORD, "versionCode": 10}).encode(), {})
    assert web.get(LATEST).status_code == 503
    assert web.get(DOWNLOAD.replace("0.2.3", "0.2.4")).status_code == 404
    fake.objects[MANIFEST] = (json.dumps({**RECORD, "sha256": "a" * 64}).encode(), {})
    assert web.get(DOWNLOAD).status_code == 404
    assert all(action == "read" for action, _ in fake.calls)


@pytest.mark.parametrize("bad", [b"{", b"\xff", b'{"secret":"private-value"}',
                                 b'{"bytes":3,' + json.dumps(RECORD).encode()[1:],
                                 b"x" * (releases.MAX_MANIFEST_BYTES + 1)],
                         ids=["json", "utf8", "private", "duplicate", "oversized"])
def test_manifest_errors_never_include_private_values(mirror, bad, caplog):
    web, fake = mirror
    fake.objects[LATEST_KEY] = (bad, {})
    response = web.get(LATEST)
    assert response.status_code == 503 and "location" not in response.headers
    assert "private-value" not in response.text + caplog.text
    assert fake.calls == [("read", LATEST_KEY)]


def test_truncated_body_is_closed(mirror, monkeypatch):
    web, fake = mirror
    body = io.BytesIO(json.dumps(RECORD).encode())
    monkeypatch.setattr(fake, "get_object", lambda **kw: {"Body": body, "ContentLength": 2000})
    assert web.get(LATEST).status_code == 503 and body.closed


@pytest.mark.parametrize("bad", [
    {"Metadata": {}}, {"Metadata": {"sha256": "0" * 64}}, {"ContentLength": len(APK) + 1},
    {"ChecksumSHA256": None}, {"ChecksumSHA256": "wrong"}, {"ChecksumType": "COMPOSITE"},
])
def test_both_release_routes_reject_unverified_apks(mirror, bad, monkeypatch):
    web, fake = mirror
    original = fake.head_object
    monkeypatch.setattr(fake, "head_object", lambda **kw: {**original(**kw), **bad})
    assert web.get(LATEST).status_code == web.get(DOWNLOAD).status_code == 503
    assert not any(action == "GET" for action, _ in fake.calls)


@pytest.mark.parametrize("failure,expected", [(403, 404), (404, 404), (500, 503), ("offline", 503)])
def test_s3_errors_are_safe_and_do_not_redirect(mirror, failure, expected, monkeypatch, caplog):
    web, fake = mirror
    def fail(**kwargs):
        if failure == "offline":
            raise EndpointConnectionError(endpoint_url="https://private-endpoint.invalid")
        raise fake.error(failure)
    monkeypatch.setattr(fake, "head_object", fail)
    for path in (LATEST, DOWNLOAD):
        response = web.get(path)
        assert response.status_code == expected and "location" not in response.headers
        assert "private-endpoint" not in response.text + caplog.text and releases.BUCKET not in response.text


@pytest.mark.parametrize("before,after", [
    (releases.HOST, "other.s3.ap-northeast-1.amazonaws.com"), (releases.HOST, releases.HOST + "@other.invalid"),
    ("https://", "http://"), (PACKAGE, "media/other"), ("X-Amz-Expires=60", "X-Amz-Expires=3600"),
    ("X-Amz-Expires=60", "X-Amz-Expires=60&X-Amz-Expires=60"), ("X-Amz-Algorithm", "Other"),
])
def test_modified_signer_output_cannot_reveal_a_private_url(mirror, before, after, monkeypatch):
    web, fake = mirror
    sign = fake.generate_presigned_url
    monkeypatch.setattr(fake, "generate_presigned_url", lambda *a, **kw: sign(*a, **kw).replace(before, after))
    response = web.get(DOWNLOAD)
    assert response.status_code == 503 and "location" not in response.headers
    assert "synthetic-token" not in response.text
