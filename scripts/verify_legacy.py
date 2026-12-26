"""Validate public release bytes; never execute the APK or print credentials."""
import argparse, hashlib, json, pathlib, re, subprocess, sys

REPO = "tpeditz/Private-vault-android-v2"
APP_ID = "com.tpeditz.privatevault.v2"
CERT = "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
EXPECTED = {"v2.0.1": 2, "v2.0.2": 3, "v2.0.3": 4, "v2.0.4": 5, "v2.1.0": 6, "v2.1.1": 7, "v2.1.2": 8}

def verify(inventory, root, tools, download):
    rows = json.loads(inventory.read_text())
    assert len(rows) == len(EXPECTED) and {r["tag"] for r in rows} == set(EXPECTED)
    for row in rows:
        tag = row["tag"]
        expected = EXPECTED[tag]
        files = root / tag
        files.mkdir(parents=True, exist_ok=True)
        assets = {a["name"]:a for a in row["assets"]}
        allowed = {"private-vault.apk","update.json"} | ({"apk-verification.json"} if tag=="v2.1.2" else set())
        assert set(assets)==allowed and len(assets)==len(row["assets"])
        for name,a in assets.items():
            url = f"https://github.com/{REPO}/releases/download/{tag}/{name}"
            assert a["url"] == url and re.fullmatch("[0-9a-f]{64}",a["sha256"])
            assert 0<a["size"]<=25*1024*1024
            p = files / name
            if download:
                subprocess.run(["curl","--fail","--silent","--show-error","--location","--proto","=https","--proto-redir","=https","--max-time","90","--retry","2","--output",str(p),url],check=True)
            b=p.read_bytes()
            assert len(b)==a["size"] and hashlib.sha256(b).hexdigest()==a["sha256"],f"{tag}/{name}: digest mismatch"
        m=json.loads((files/"update.json").read_text())
        apk=assets["private-vault.apk"]
        assert m["schemaVersion"]==1 and m["applicationId"]==APP_ID and m["versionName"]==tag[1:] and m["versionCode"]==expected
        assert m["apkUrl"]==apk["url"] and m["sizeBytes"]==apk["size"] and m["sha256"]==apk["sha256"]
        assert m["signingCertSha256"].replace(":","").lower()==CERT
        apkfile=files/"private-vault.apk"
        verifyout=subprocess.check_output([str(tools/"apksigner"),"verify","--verbose","--print-certs",str(apkfile)],text=True)
        signers=re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]+)$",verifyout,re.M)
        assert signers==[CERT],f"{tag}: wrong signer"
        badging=subprocess.check_output([str(tools/"aapt2"),"dump","badging",str(apkfile)],text=True)
        assert f"package: name='{APP_ID}' versionCode='{expected}' versionName='{tag[1:]}'" in badging, f"{tag}: APK metadata mismatch"
        assert not re.search(r"^application-debuggable",badging,re.M),f"{tag}: debuggable APK"
        notes=m.get("releaseNotes")
        assert isinstance(notes,str) and len(notes)<=4000
        (files/"mirror-notes.txt").write_text("Archived copy of an existing official production APK. This draft is not an OTA approval.\n\n"+notes+"\n")
        print(f"Verified {tag}: APK identity, signature, metadata, size and SHA-256.",flush=True)

if __name__=="__main__":
    if not __debug__: raise SystemExit("Assertions must be enabled")
    p=argparse.ArgumentParser()
    p.add_argument("--inventory",type=pathlib.Path,required=True)
    p.add_argument("--root",type=pathlib.Path,required=True)
    p.add_argument("--tools",type=pathlib.Path,required=True)
    p.add_argument("--download",action="store_true")
    a=p.parse_args()
    verify(a.inventory,a.root,a.tools,a.download)
