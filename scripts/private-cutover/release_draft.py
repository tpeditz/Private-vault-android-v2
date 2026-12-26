#!/usr/bin/env python3
"""Draft-only handoff, monotonic release checks and owner-protected promotion."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import urllib.request

REPO="tpeditz/Private-vault-android-v2"
REPO_ID="1446021475"
APP="com.tpeditz.privatevault.v2"
CERT="3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
MAX_APK=25*1024*1024
def require(test,reason):
    if not test:raise ValueError(reason)
def version(v):
    require(isinstance(v,str) and re.fullmatch(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}",v) is not None,"Invalid version")
    return tuple(map(int,v.split(".")))
def number(v):
    return type(v) is int and v>0
def sha(path):
    with path.open("rb") as f:return hashlib.file_digest(f,"sha256").hexdigest()
def json_file(path,limit=262144):
    require(path.stat().st_size<=limit,"Metadata too large")
    return json.loads(path.read_text())
def guard():
    require(os.environ["GITHUB_REPOSITORY"]==REPO and os.environ["GITHUB_REPOSITORY_ID"]==REPO_ID and os.environ["GITHUB_REF"]=="refs/heads/main","Cutover has not been completed")
    require(os.environ["GITHUB_ACTOR"]==os.environ["GITHUB_TRIGGERING_ACTOR"]=="tpeditz","Only repository owner may release")
def gh(*args):
    return subprocess.run(["gh",*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=180,check=True).stdout
def api(path):
    return json.loads(gh("api",path))
def all_releases():
    pages=json.loads(gh("api",f"repos/{REPO}/releases?per_page=100","--paginate","--slurp"))
    return [r for page in pages for r in page]
def manifest(root):
    m=json_file(root/"update.json")
    v=m["versionName"];version(v)
    require(m["schemaVersion"]==1 and m["applicationId"]==APP and m["signingCertSha256"].replace(":","").lower()==CERT,"Unexpected app or signer")
    require(number(m["versionCode"]) and 8<m["versionCode"]<=2147483647,"Invalid version code")
    require(m["apkUrl"]==f"https://github.com/{REPO}/releases/download/v{v}/private-vault.apk","Wrong canonical download URL")
    require(number(m["sizeBytes"]) and m["sizeBytes"]<=MAX_APK and (root/"private-vault.apk").stat().st_size==m["sizeBytes"] and sha(root/"private-vault.apk")==m["sha256"],"APK digest or size mismatch")
    require(isinstance(m["releaseNotes"],str) and 0<len(m["releaseNotes"])<=4000,"Invalid public release notes")
    return m
def monotonic(m,old):
    require(m["versionCode"]>old["versionCode"] and version(m["versionName"])>version(old["versionName"]),"Release must be newer than current public version")
def check_latest(m):
    r=api(f"repos/{REPO}/releases/latest")
    require(not r["draft"] and not r["prerelease"] and r["tag_name"].startswith("v"),"Current latest release invalid")
    v=r["tag_name"][1:];version(v)
    assets=[a for a in r["assets"] if a["name"]=="update.json"]
    require(len(assets)==1,"Current manifest missing")
    a=assets[0];url=f"https://github.com/{REPO}/releases/download/v{v}/update.json"
    require(a["browser_download_url"]==url and a["state"]=="uploaded" and number(a["size"]) and a["size"]<=262144,"Current manifest locator invalid")
    with urllib.request.urlopen(urllib.request.Request(url,headers={"User-Agent":"PrivateVault-Release"}),timeout=45) as response:
        b=response.read(a["size"]+1)
    require(len(b)==a["size"] and a["digest"]=="sha256:"+hashlib.sha256(b).hexdigest(),"Current manifest digest mismatch")
    old=json.loads(b)
    require(old["schemaVersion"]==1 and old["applicationId"]==APP and old["signingCertSha256"].replace(":","").lower()==CERT and old["versionName"]==v and number(old["versionCode"]),"Invalid current manifest")
    monotonic(m,old)
def validate_metadata(r,tag,commit,draft,names,release_id=None):
    require(r["tag_name"]==tag and r["target_commitish"]==commit and r["draft"] is draft and r["prerelease"] is False and number(r["id"]),"Release identity mismatch")
    if release_id is not None:require(r["id"]==release_id,"Release ID mismatch")
    require(len(r["assets"])==len(names) and {a["name"] for a in r["assets"]}==set(names),"Unexpected release asset list")
    temp=set()
    for a in r["assets"]:
        require(number(a["id"]) and number(a["size"]) and a["state"]=="uploaded" and re.fullmatch(r"sha256:[0-9a-f]{64}",a["digest"]) is not None,"Invalid asset metadata")
        n=a["name"];limit=MAX_APK if n=="private-vault.apk" else 262144
        require(a["size"]<=limit,"Oversized asset")
        prefix=f"https://github.com/{REPO}/releases/download/"
        if a["browser_download_url"]!=prefix+tag+"/"+n:
            match=re.fullmatch(re.escape(prefix)+r"(untagged-[a-f0-9]{20})/"+re.escape(n),a["browser_download_url"])
            require(draft and match is not None,"Wrong public asset URL")
            temp.add(match.group(1))
    require(len(temp)<=1,"Inconsistent draft locator")
def match_files(r,root):
    for a in r["assets"]:
        p=root/a["name"]
        require(p.is_file() and p.stat().st_size==a["size"] and a["digest"]=="sha256:"+sha(p),"Release asset bytes do not match")
def output(**kwargs):
    with open(os.environ["GITHUB_OUTPUT"],"a") as f:
        for k,v in kwargs.items():
            require(re.fullmatch(r"[a-z_]+",k) is not None and "\n" not in str(v),"Invalid output")
            f.write(f"{k}={v}\n")
def create(root,identity_path):
    m=manifest(root);check_latest(m);tag="v"+m["versionName"];commit=os.environ["GITHUB_SHA"]
    identity=json_file(identity_path)
    require(identity["applicationId"]==APP and identity["versionName"]==m["versionName"] and identity["versionCode"]==m["versionCode"] and identity["releaseNotes"]==m["releaseNotes"] and identity["sourceRepositoryId"]==1469699225,"Source identity mismatch")
    require(re.fullmatch(r"[1-9][0-9]{0,19}",identity["sourceRunId"]) is not None and re.fullmatch(r"[a-f0-9]{40}",identity["sourceCommit"]) is not None,"Invalid source provenance")
    require(not any(r["tag_name"]==tag for r in all_releases()),"Release tag already exists")
    # Also reject an existing git tag rather than attaching a release to it.
    refs=json.loads(gh("api",f"repos/{REPO}/git/matching-refs/tags/{tag}"))
    require(not any(x["ref"]=="refs/tags/"+tag for x in refs),"Git tag already exists")
    notes=root/"release-notes.txt";notes.write_text(m["releaseNotes"])
    gh("release","create",tag,str(root/"private-vault.apk"),str(root/"update.json"),"--draft","--target",commit,"--repo",REPO,"--title","Private Vault "+m["versionName"],"--notes-file",str(notes))
    found=[r for r in all_releases() if r["tag_name"]==tag]
    require(len(found)==1,"Draft missing or ambiguous")
    r=found[0];validate_metadata(r,tag,commit,True,{"private-vault.apk","update.json"});match_files(r,root)
    output(tag=tag,release_id=r["id"],source_commit=identity["sourceCommit"],source_run_id=identity["sourceRunId"],signed_sha=m["sha256"])
    print("Signed APK staged only in an unpublished draft.")
def checked_id(value):
    require(re.fullmatch(r"[1-9][0-9]{0,19}",value) is not None,"Invalid release ID")
    return int(value)
def load_draft(tag,release_id):
    version(tag[1:]);require(tag.startswith("v"),"Invalid tag")
    r=api(f"repos/{REPO}/releases/{checked_id(release_id)}")
    validate_metadata(r,tag,os.environ["GITHUB_SHA"],True,{"private-vault.apk","update.json"},int(release_id))
    return r
def download(root,tag,release_id,signed_sha):
    r=load_draft(tag,release_id)
    root.mkdir(parents=True,exist_ok=False)
    for a in r["assets"]:
        path=root/a["name"]
        with path.open("xb") as out:
            subprocess.run(["gh","api","-H","Accept: application/octet-stream",f"repos/{REPO}/releases/assets/{a['id']}"],stdout=out,stderr=subprocess.DEVNULL,check=True,timeout=120)
    match_files(r,root);m=manifest(root)
    require(m["sha256"]==signed_sha and "v"+m["versionName"]==tag,"Different signed artifact")
    (root/"draft.json").write_text(json.dumps(r))
    print("Exact unpublished draft bytes verified.")
def attach(root,tag,release_id):
    r=load_draft(tag,release_id);match_files(r,root)
    m=manifest(root);check_latest(m)
    receipt=json_file(root/"apk-verification.json")
    claim=json.loads(receipt["payload"])
    apk=next(a for a in r["assets"] if a["name"]=="private-vault.apk")
    require(claim["assetId"]==apk["id"] and claim["sha256"]==m["sha256"] and claim["apkUrl"]==m["apkUrl"],"Receipt does not bind the draft APK")
    gh("release","upload",tag,str(root/"apk-verification.json"),"--repo",REPO)
    final=api(f"repos/{REPO}/releases/{checked_id(release_id)}")
    validate_metadata(final,tag,os.environ["GITHUB_SHA"],True,{"private-vault.apk","update.json","apk-verification.json"},int(release_id));match_files(final,root)
    print("Exact signed receipt attached to unpublished draft.")
def promote(root,tag,release_id):
    m=manifest(root);check_latest(m)
    # The verified immutable website download must already serve the exact signed bytes.
    url=f"https://tpvault.pages.dev/downloads/{m['sha256']}/private-vault.apk"
    with urllib.request.urlopen(urllib.request.Request(url,headers={"User-Agent":"PrivateVault-Release"}),timeout=90) as response:
        b=response.read(m["sizeBytes"]+1)
    require(len(b)==m["sizeBytes"] and hashlib.sha256(b).hexdigest()==m["sha256"],"Website APK not yet verified")
    r=api(f"repos/{REPO}/releases/{checked_id(release_id)}")
    validate_metadata(r,tag,os.environ["GITHUB_SHA"],True,{"private-vault.apk","update.json","apk-verification.json"},int(release_id));match_files(r,root)
    gh("release","edit",tag,"--draft=false","--latest","--repo",REPO)
    final=api(f"repos/{REPO}/releases/{checked_id(release_id)}")
    validate_metadata(final,tag,os.environ["GITHUB_SHA"],False,{"private-vault.apk","update.json","apk-verification.json"},int(release_id));match_files(final,root)
    require(api(f"repos/{REPO}/releases/latest")["id"]==int(release_id),"Published release not latest")
    for a in final["assets"]:
        with urllib.request.urlopen(urllib.request.Request(a["browser_download_url"],headers={"User-Agent":"PrivateVault-Release"}),timeout=90) as response:
            b=response.read(a["size"]+1)
        require(len(b)==a["size"] and "sha256:"+hashlib.sha256(b).hexdigest()==a["digest"],"Published bytes differ")
    print("Exact signed release publicly verified. Admin activation remains a separate controlled step.")
if __name__=="__main__":
    try:
        guard();action,*args=sys.argv[1:];root=Path(args.pop(0))
        if action=="create":create(root,Path(args[0]))
        elif action=="download":download(root,*args)
        elif action=="attach":attach(root,*args)
        elif action=="promote":promote(root,*args)
        else:raise ValueError()
    except Exception:
        raise SystemExit("Release draft operation stopped safely. Check existing draft state before retrying; never overwrite an existing release.")
