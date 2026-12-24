"""Publish one locally verified APK to KeepSite's private S3 mirror. No GitHub writes."""
import argparse
import base64
from contextlib import closing
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

import boto3
from botocore.config import Config
from botocore.exceptions import ClientError

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))
from backend.android_releases import AndroidRelease, BUCKET, MAX_MANIFEST_BYTES, PREFIX, REGION, decode_manifest

OWNER = "125647512944"
LATEST = f"{PREFIX}/latest.json"
APK_TYPE = "application/vnd.android.package-archive"
JSON_TYPE = "application/json"


def run(*args):
    binary = shutil.which(args[0])
    if not binary:
        raise RuntimeError(f"{args[0]} is required on PATH")
    return subprocess.run([binary, *args[1:]], check=True, cwd=ROOT, capture_output=True,
                          encoding="utf-8", errors="replace").stdout


def local_release(directory, notes):
    info = json.loads((directory / "apk-verification.json").read_text(encoding="utf-8-sig"))
    release = AndroidRelease.model_validate({**{k: info[k] for k in AndroidRelease.model_fields if k != "notes"},
                                            "notes": notes.strip()})
    if (info.get("buildType") != "release" or info.get("debuggable") is not False or
            run("git", "rev-parse", "HEAD").strip() != release.sourceCommit or run("git", "status", "--porcelain")):
        raise ValueError("Expected an unmodified release checkout at the recorded commit")
    path = directory / release.artifact
    if path.is_symlink() or not path.is_file() or path.stat().st_size != release.bytes:
        raise ValueError("Missing APK or wrong size")
    digest = hashlib.sha256(path.read_bytes()).hexdigest()
    if digest != release.sha256:
        raise ValueError("APK SHA-256 mismatch")
    manifest = run("aapt", "dump", "badging", str(path))
    package = f"package: name='{release.applicationId}' versionCode='{release.versionCode}' versionName='{release.versionName}'"
    if (not manifest.startswith(package) or "application-debuggable" in manifest or
            f"sdkVersion:'{release.minSdk}'" not in manifest):
        raise ValueError("APK package, version or build type mismatch")
    certs = run("apksigner", "verify", "--verbose", "--print-certs", str(path))
    if (re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)", certs) != [release.certificateSha256]
            or not re.search(r"Verified using v2 scheme .*: true", certs)):
        raise ValueError("Unexpected APK signer")
    config = run("apkanalyzer", "dex", "code", "--class", release.applicationId + ".BuildConfig", str(path))
    if (f'API_BASE_URL:Ljava/lang/String; = "{release.apiBaseUrl}"' not in config or
            'BUILD_TYPE:Ljava/lang/String; = "release"' not in config or "DEBUG:Z = false" not in config):
        raise ValueError("Unexpected API origin or build configuration")
    return release, path


def read_latest(s3):
    try:
        result = s3.get_object(Bucket=BUCKET, Key=LATEST, ExpectedBucketOwner=OWNER)
    except ClientError as error:
        if error.response["Error"]["Code"] == "NoSuchKey":
            return None, None
        raise
    with closing(result["Body"]) as stream:
        data = stream.read(MAX_MANIFEST_BYTES + 1)
    if len(data) > MAX_MANIFEST_BYTES or len(data) != result["ContentLength"]:
        raise ValueError("Invalid current S3 manifest")
    return decode_manifest(data), result["ETag"]


def put(s3, key, body, size, content_type, digest, *, etag=None):
    checksum = base64.b64encode(bytes.fromhex(digest)).decode("ascii")
    condition = {"IfMatch": etag} if etag else {"IfNoneMatch": "*"}
    attachment = {"ContentDisposition": f'attachment; filename="{key.split("/")[-1]}"'} if content_type == APK_TYPE else {}
    try:
        s3.put_object(Bucket=BUCKET, Key=key, ExpectedBucketOwner=OWNER, Body=body, ContentLength=size,
                      ContentType=content_type, ServerSideEncryption="AES256", ChecksumSHA256=checksum,
                      CacheControl="no-store" if key == LATEST else "private, max-age=0",
                      Metadata={"sha256": digest}, **condition, **attachment)
    except ClientError as error:
        # A retry may find immutable bytes from an interrupted publish. Never overwrite them.
        if key == LATEST or error.response["Error"]["Code"] != "PreconditionFailed":
            raise
    head = s3.head_object(Bucket=BUCKET, Key=key, ExpectedBucketOwner=OWNER, ChecksumMode="ENABLED")
    if (head["ContentLength"] != size or head.get("ContentType") != content_type or
            head.get("ChecksumSHA256") != checksum or head.get("ChecksumType") not in (None, "FULL_OBJECT") or
            head.get("Metadata", {}).get("sha256") != digest or
            head.get("ServerSideEncryption") != "AES256" or
            any(head.get(field) != value for field, value in attachment.items())):
        raise ValueError(f"Stored object failed verification: {key}")


def publish(s3, release, path):
    current, etag = read_latest(s3)
    if current and current != release:
        previous = tuple(map(int, current.versionName.split(".")))
        upcoming = tuple(map(int, release.versionName.split(".")))
        if upcoming <= previous or release.versionCode <= current.versionCode:
            raise ValueError("The mirror already contains this version or a newer one")
    body = release.model_dump_json().encode("utf-8")
    if len(body) > MAX_MANIFEST_BYTES:
        raise ValueError("Release notes exceed the mirror metadata budget")
    digest = hashlib.sha256(body).hexdigest()
    folder = f"{PREFIX}/{release.sha256}"
    with path.open("rb") as apk:
        put(s3, f"{folder}/{release.artifact}", apk, release.bytes, APK_TYPE, release.sha256)
    put(s3, f"{folder}/manifest.json", body, len(body), JSON_TYPE, digest)
    print("Verified the immutable APK and manifest. Direct SHA download is available.", flush=True)
    if current != release:
        put(s3, LATEST, body, len(body), JSON_TYPE, digest, etag=etag)
    if read_latest(s3)[0] != release:
        raise ValueError("The published pointer changed during verification")
    print("Confirmed the latest S3 manifest points to this release.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Signed APK, apk-verification.json and notes.txt")
    parser.add_argument("--execute", action="store_true", help="Upload and publish on S3 only")
    args = parser.parse_args()
    directory = args.directory.resolve(strict=True)
    release, path = local_release(directory, (directory / "notes.txt").read_text(encoding="utf-8-sig"))
    print("Verified", release.artifact, release.bytes, release.sha256, release.sourceCommit)
    if not args.execute:
        print("Local verification only. No remote changes.")
        return
    config = Config(signature_version="s3v4", s3={"addressing_style": "virtual"}, connect_timeout=10, read_timeout=90)
    with closing(boto3.client("sts", region_name=REGION, endpoint_url=f"https://sts.{REGION}.amazonaws.com")) as sts:
        if sts.get_caller_identity()["Account"] != OWNER:
            raise ValueError("Unexpected AWS account")
    with closing(boto3.client("s3", region_name=REGION, config=config,
                              endpoint_url=f"https://s3.{REGION}.amazonaws.com")) as s3:
        publish(s3, release, path)
    print(f"Published {release.versionName} to the S3 mirror only")


if __name__ == "__main__":
    main()
