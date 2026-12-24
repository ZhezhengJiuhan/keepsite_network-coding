"""The S3 release pointer only moves after both immutable objects are verified."""
import base64
import hashlib
from io import BytesIO
import json

from botocore.exceptions import ClientError
import pytest

from scripts import publish_android_mirror as mirror


def failure(code):
    return ClientError({"Error": {"Code": code, "Message": "test"}}, "fixture")


class Bucket:
    def __init__(self):
        self.items = {}
        self.writes = []
        self.corrupt = ""
        self.race = False

    def get_object(self, *, Bucket, Key, ExpectedBucketOwner):
        assert Bucket == mirror.BUCKET and ExpectedBucketOwner == mirror.OWNER
        if Key not in self.items:
            raise failure("NoSuchKey")
        data, meta = self.items[Key]
        return dict(meta, Body=BytesIO(data))

    def head_object(self, *, Bucket, Key, ExpectedBucketOwner, ChecksumMode):
        assert Bucket == mirror.BUCKET and ExpectedBucketOwner == mirror.OWNER and ChecksumMode == "ENABLED"
        meta = self.items[Key][1]
        if self.corrupt == "partial" and Key.endswith(".apk"):
            return dict(meta, ChecksumType="COMPOSITE")
        if self.corrupt and Key.endswith(self.corrupt):
            return dict(meta, ChecksumSHA256="invalid")
        return meta

    def put_object(self, *, Bucket, Key, Body, ExpectedBucketOwner, **params):
        assert Bucket == mirror.BUCKET and ExpectedBucketOwner == mirror.OWNER
        assert Key.startswith(mirror.PREFIX + "/") and "ACL" not in params
        if Key == mirror.LATEST and self.race:
            raise failure("PreconditionFailed")
        if "IfMatch" in params:
            assert Key == mirror.LATEST and params.pop("IfMatch") == self.items[Key][1]["ETag"]
        else:
            assert params.pop("IfNoneMatch") == "*"
            if Key in self.items:
                raise failure("PreconditionFailed")
        data = Body if isinstance(Body, bytes) else Body.read()
        sha = hashlib.sha256(data)
        assert params["ChecksumSHA256"] == base64.b64encode(sha.digest()).decode()
        assert params["Metadata"] == {"sha256": sha.hexdigest()}
        assert params["ContentLength"] == len(data)
        assert params["ServerSideEncryption"] == "AES256"
        if Key.endswith(".apk"):
            assert params["ContentDisposition"] == 'attachment; filename="' + Key.split("/")[-1] + '"'
        self.writes.append(Key)
        self.items[Key] = data, dict(params, ETag='"etag-' + sha.hexdigest() + '"')


def artifact(tmp_path, version="0.2.3", code=9, raw=b"demo"):
    path = tmp_path / f"keepsite-v{version}-android.apk"
    path.write_bytes(raw)
    value = mirror.AndroidRelease(
        applicationId="io.github.youxiangyu.keepsite", versionName=version, versionCode=code, artifact=path.name,
        bytes=len(raw), sha256=hashlib.sha256(raw).hexdigest(), sourceCommit="a" * 40, minSdk=26,
        certificateSha256="a13e743fd6754fddbe15c96e602d6bec10c6ba85019ea3c73488df25a802ca04",
        apiBaseUrl="https://keepsite.space", notes="测试版本")
    return value, path


def test_publishes_verified_bytes_then_manifest_then_conditionally_advances_pointer(tmp_path):
    store = Bucket()
    first, file = artifact(tmp_path)
    mirror.publish(store, first, file)
    folder = mirror.PREFIX + "/" + first.sha256
    assert store.writes == [folder + "/" + file.name, folder + "/manifest.json", mirror.LATEST]
    assert mirror.read_latest(store)[0] == first
    mirror.publish(store, first, file)
    assert len(store.writes) == 3
    next_release, path = artifact(tmp_path, "0.2.10", 10, b"other release")
    mirror.publish(store, next_release, path)
    assert store.writes[-1] == mirror.LATEST
    assert mirror.read_latest(store)[0] == next_release


@pytest.mark.parametrize("bad", [".apk", "/manifest.json", "partial"])
def test_bad_upload_never_becomes_latest_and_verified_retry_is_safe(tmp_path, bad):
    store = Bucket()
    release, path = artifact(tmp_path)
    store.corrupt = bad
    with pytest.raises(ValueError, match="failed verification"):
        mirror.publish(store, release, path)
    assert mirror.LATEST not in store.items
    store.corrupt = ""
    mirror.publish(store, release, path)
    assert len(store.writes) == 3


@pytest.mark.parametrize(("version", "code"), [("0.2.3", 9), ("0.2.5", 8), ("0.2.1", 10)])
def test_never_downgrade_or_replace_existing_version(tmp_path, version, code):
    store = Bucket()
    initial, path = artifact(tmp_path)
    mirror.publish(store, initial, path)
    with pytest.raises(ValueError, match="already contains"):
        mirror.publish(store, *artifact(tmp_path, version, code, b"replacement"))
    assert mirror.read_latest(store)[0] == initial and len(store.writes) == 3


def test_pointer_race_does_not_overwrite_a_concurrent_publish(tmp_path):
    store = Bucket()
    initial, path = artifact(tmp_path)
    mirror.publish(store, initial, path)
    store.race = True
    with pytest.raises(ClientError, match="PreconditionFailed"):
        mirror.publish(store, *artifact(tmp_path, "0.3.0", 10, b"other release"))
    assert mirror.read_latest(store)[0] == initial


def test_ambiguous_existing_pointer_stops_before_any_new_upload(tmp_path):
    store = Bucket()
    mirror.publish(store, *artifact(tmp_path))
    data, head = store.items[mirror.LATEST]
    bad = b'{"versionCode":5,' + data[1:]
    store.items[mirror.LATEST] = (bad, dict(head, ContentLength=len(bad)))
    with pytest.raises(ValueError):
        mirror.publish(store, *artifact(tmp_path, "0.2.4", 10, b"another APK"))
    assert len(store.writes) == 3


def test_local_release_requires_clean_checked_in_identity_and_same_origin(tmp_path, monkeypatch):
    release, path = artifact(tmp_path)
    info = release.model_dump(exclude={"notes"})
    info.update(buildType="release", debuggable=False)
    (tmp_path / "apk-verification.json").write_text(json.dumps(info), encoding="utf-8")
    outputs = {
        "rev-parse": release.sourceCommit, "status": "",
        "dump": "package: name='io.github.youxiangyu.keepsite' versionCode='9' versionName='0.2.3'\nsdkVersion:'26'",
        "verify": f"Verified using v2 scheme (APK Signature Scheme v2): true\nSigner #1 certificate SHA-256 digest: {release.certificateSha256}",
        "dex": 'API_BASE_URL:Ljava/lang/String; = "https://keepsite.space"\nBUILD_TYPE:Ljava/lang/String; = "release"\nDEBUG:Z = false',
    }
    monkeypatch.setattr(mirror, "run", lambda _, action, *args: outputs[action])
    assert mirror.local_release(tmp_path, "测试版本") == (release, path)
    for key in outputs:
        original = outputs[key]
        outputs[key] = "bad"
        with pytest.raises(ValueError):
            mirror.local_release(tmp_path, "测试版本")
        outputs[key] = original
    path.write_bytes(b"fake")
    with pytest.raises(ValueError, match="SHA-256"):
        mirror.local_release(tmp_path, "测试版本")
