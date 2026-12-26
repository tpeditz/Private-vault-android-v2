#!/usr/bin/env python3
"""Inspect the staged APK on a secret-free ephemeral Linux runner."""
import hashlib
import json
import os
from pathlib import Path
import re
import resource
import subprocess
import sys
import tempfile
import uuid

REPO = "tpeditz/Private-vault-android-v2"
APP = "com.tpeditz.privatevault.v2"
CERT = "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
SDK = "36.1.0"
SDK_CONTAINER = "docker.io/library/ubuntu@sha256:2cdbdced2e493da98397988c0b9d4da21e8d4e4294a9bda51ee17d2df95e246a"
MAX_BYTES = 262144000
MAX_OUTPUT = 262144

def require(ok, message):
    if not ok:
        raise ValueError(message)

def normalize_cert(value):
    require(isinstance(value, str) and re.fullmatch(r"(?:[0-9a-fA-F]{64}|(?:[0-9a-fA-F]{2}:){31}[0-9a-fA-F]{2})", value), "Invalid certificate format")
    return value.replace(":", "").lower()

def identity(manifest_path, apk):
    require(manifest_path.stat().st_size <= 262144, "Manifest too large")
    m = json.loads(manifest_path.read_text(encoding="utf-8"))
    version = m["versionName"]
    require(isinstance(version, str) and re.fullmatch(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}", version), "Invalid version")
    require(type(m["versionCode"]) is int and 1 <= m["versionCode"] <= 2147483647, "Invalid code")
    require(type(m["schemaVersion"]) is int and m["schemaVersion"] == 1 and m["applicationId"] == APP and normalize_cert(m["signingCertSha256"]) == CERT, "Invalid application or certificate")
    prefix = f"https://github.com/{REPO}/releases/download/v{version}/"
    require(m["apkUrl"] in (prefix + "private-vault.apk", prefix + f"private-vault-{version}.apk"), "Invalid APK URL")
    size = apk.stat().st_size
    require(type(m["sizeBytes"]) is int and 0 < size <= MAX_BYTES and size == m["sizeBytes"], "Wrong APK size")
    with apk.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    require(digest == m["sha256"], "Wrong APK hash")
    result = {k: m[k] for k in ("applicationId", "versionName", "versionCode", "sha256", "sizeBytes", "signingCertSha256", "apkUrl")}
    result["signingCertSha256"] = CERT
    return result

def check_sdk(signer, badging, m):
    lines = signer.splitlines()
    certs = [line for line in lines if re.match(r"^Signer #\d+ certificate SHA-256 digest:", line)]
    require("Verifies" in lines and "Verified using v2 scheme (APK Signature Scheme v2): true" in lines
            and "Number of signers: 1" in lines and certs == [f"Signer #1 certificate SHA-256 digest: {CERT}"], "Invalid APK signature")
    info = badging.splitlines()
    packages = [line for line in info if line.startswith("package:")]
    expected = f"package: name='{APP}' versionCode='{m['versionCode']}' versionName='{m['versionName']}'"
    require(len(packages) == 1 and packages[0] == info[0]
            and (packages[0] == expected or packages[0].startswith(expected + " "))
            and not re.search(r"versionCodeMajor=|split=", packages[0])
            and not any(line.startswith("application-debuggable") for line in info), "Invalid APK metadata")

def sdk_output(apk, args):
    # No repository or runner home, network, token, signing material, writable
    # host mounts or inherited environment is visible to the SDK parser.
    sdk = Path(os.environ["ANDROID_HOME"]) / "build-tools" / SDK
    java = Path(os.environ["JAVA_HOME"])
    # Pins derived from the official Linux 36.1.0 SDK archive, independently
    # checked against the Android repository's published archive checksum.
    for name, expected in (
        ("aapt2", "012764928a2e5ad747531f669fcda1cf2ccd2d0b6eb8bdb728807c17e3cf16d0"),
        ("lib/apksigner.jar", "71e18adf733f5e112d1f062dbe6b0c2eb439a4d7c773d083c42a703c66f56df1"),
    ):
        with (sdk / name).open("rb") as file:
            require(hashlib.file_digest(file, "sha256").hexdigest() == expected, "SDK tool pin mismatch")
    name = "pv-sdk-" + uuid.uuid4().hex
    # Default Docker seccomp and AppArmor remain enabled. The image is pulled
    # separately before inspecting the APK, and never pulled by this command.
    base = ["/usr/bin/docker", "run", "--pull=never", "--platform=linux/amd64",
            "--rm", "--name", name, "--network=none", "--ipc=none", "--read-only",
            "--cap-drop=ALL", "--security-opt=no-new-privileges:true",
            "--user=65534:65534", "--pids-limit=128", "--memory=768m", "--cpus=2",
            "--log-driver=none", "--tmpfs=/tmp:rw,nosuid,nodev,noexec,size=64m",
            "--workdir=/tmp", "--env=HOME=/tmp",
            "--mount", f"type=bind,source={sdk.resolve()},target=/sdk,readonly",
            "--mount", f"type=bind,source={java.resolve()},target=/jdk,readonly",
            "--mount", f"type=bind,source={apk.resolve()},target=/input.apk,readonly",
            SDK_CONTAINER]
    def limit():
        resource.setrlimit(resource.RLIMIT_FSIZE, (MAX_OUTPUT, MAX_OUTPUT))
    with tempfile.TemporaryFile() as out:
        try:
            subprocess.run(base + args, stdout=out, stderr=subprocess.DEVNULL,
                           stdin=subprocess.DEVNULL, env={}, check=True, timeout=60, preexec_fn=limit)
        finally:
            # Clean up only this invocation's container, including on timeout.
            subprocess.run(["/usr/bin/docker", "rm", "-f", name], stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL, stdin=subprocess.DEVNULL, env={}, timeout=15)
        out.seek(0)
        raw = out.read(MAX_OUTPUT + 1)
        require(len(raw) <= MAX_OUTPUT, "SDK output too large")
        return raw.decode("utf-8", errors="strict")

def main():
    manifest, apk, output = map(Path, sys.argv[1:])
    m = identity(manifest, apk)
    signer = sdk_output(apk, ["/jdk/bin/java", "-XX:ActiveProcessorCount=2", "-Xmx384m", "-jar", "/sdk/lib/apksigner.jar", "verify", "--verbose", "--print-certs", "-Werr", "/input.apk"])
    badging = sdk_output(apk, ["/sdk/aapt2", "dump", "badging", "/input.apk"])
    check_sdk(signer, badging, m)
    require(m == identity(manifest, apk), "APK or manifest changed during inspection")
    output.write_text(json.dumps(m), encoding="utf-8")

if __name__ == "__main__":
    main()

