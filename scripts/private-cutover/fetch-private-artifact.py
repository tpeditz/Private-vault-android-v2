#!/usr/bin/env python3
"""Protected intake of just the unsigned APK from the exact private source run."""
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import zipfile

OWNER = "tpeditz"
OWNER_ID = 131423217
SOURCE_ID = 1469699225
PUBLIC_ID = 1446021475
APP = "com.tpeditz.privatevault.v2"
WORKFLOW = ".github/workflows/build-private-release.yml"
ARTIFACT = "private-vault-unsigned-production"
APK = "private-vault-unsigned.apk"
IDENTITY = "build-identity.json"
MAX_APK = 262144000
MAX_META = 32768
MAX_ZIP = MAX_APK + 1048576
def require(test, reason):
    if not test:
        raise ValueError(reason)
def number(v):
    return type(v) is int and v > 0
def hex64(v):
    return isinstance(v,str) and re.fullmatch(r"[a-f0-9]{64}",v) is not None
def validate_repository(repo):
    require(repo["id"]==SOURCE_ID and repo["private"] is True and repo["owner"]["id"]==OWNER_ID and repo["owner"]["login"]==OWNER, "Not the authorized private repository")
    name=repo["full_name"]
    require(isinstance(name,str) and re.fullmatch(r"tpeditz/[A-Za-z0-9_.-]+",name) is not None and name.split("/")[-1] not in (".",".."),"Invalid source repository name")
    return name
def validate_run(run,run_id):
    require(run["id"]==run_id and run["repository"]["id"]==SOURCE_ID and run["head_repository"]["id"]==SOURCE_ID, "Run repository mismatch")
    require(run["status"]=="completed" and run["conclusion"]=="success" and run["event"]=="workflow_dispatch","Source build not successfully completed")
    require(run["head_branch"]=="main" and run["path"] in (WORKFLOW,WORKFLOW+"@refs/heads/main"),"Unexpected workflow or branch")
    require(run["actor"]["id"]==OWNER_ID and run["triggering_actor"]["id"]==OWNER_ID,"Run not initiated by the owner")
    require(number(run["run_attempt"]) and re.fullmatch(r"[a-f0-9]{40}",run["head_sha"]) is not None,"Invalid run provenance")
def validate_artifact(data, run_id):
    require(data["total_count"]==1 and len(data["artifacts"])==1,"Expected exactly one build artifact")
    a=data["artifacts"][0]
    require(a["name"]==ARTIFACT and a["expired"] is False and number(a["id"]),"Unexpected or expired artifact")
    require(number(a["size_in_bytes"]) and a["size_in_bytes"]<=MAX_ZIP,"Artifact exceeds limit")
    require(isinstance(a["digest"],str) and a["digest"].startswith("sha256:") and hex64(a["digest"][7:]),"Missing GitHub artifact digest")
    require(a["workflow_run"]["id"]==run_id and a["workflow_run"]["repository_id"]==SOURCE_ID and a["workflow_run"]["head_repository_id"]==SOURCE_ID,"Artifact provenance mismatch")
    return a
def unpack(archive, dest, artifact, run):
    require(archive.stat().st_size==artifact["size_in_bytes"],"Archive size mismatch")
    with archive.open("rb") as f: require(hashlib.file_digest(f,"sha256").hexdigest()==artifact["digest"][7:],"Archive digest mismatch")
    with zipfile.ZipFile(archive) as z:
        entries=z.infolist()
        require(len(entries)==2 and {e.filename for e in entries}=={APK,IDENTITY},"Unexpected archive contents")
        for e in entries:
            require(not e.is_dir() and not stat.S_ISLNK(e.external_attr>>16) and not(e.flag_bits&1),"Unsafe archive entry")
            require(0<e.file_size<=(MAX_APK if e.filename==APK else MAX_META),"Archive entry exceeds limit")
        meta=json.loads(z.read(IDENTITY))
        keys={"schemaVersion","purpose","sourceRepositoryId","sourceCommit","sourceRunId","sourceRunAttempt","applicationId","versionCode","versionName","sha256","sizeBytes","releaseNotes"}
        require(set(meta)==keys and meta["schemaVersion"]==1 and meta["purpose"]=="private-vault-unsigned-release" and meta["sourceRepositoryId"]==SOURCE_ID,"Wrong build metadata")
        require(meta["sourceCommit"]==run["head_sha"] and meta["sourceRunId"]==str(run["id"]) and meta["sourceRunAttempt"]==run["run_attempt"],"Build metadata provenance mismatch")
        require(meta["applicationId"]==APP and number(meta["versionCode"]) and 8<meta["versionCode"]<=2147483647,"Unapproved package/version")
        require(isinstance(meta["versionName"],str) and re.fullmatch(r"[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}",meta["versionName"]) is not None,"Invalid version")
        require(isinstance(meta["releaseNotes"],str) and 0<len(meta["releaseNotes"])<=4000 and all(ord(c)>=32 or c in "\n\t" for c in meta["releaseNotes"]),"Invalid release notes")
        require(hex64(meta["sha256"]) and meta["sizeBytes"]==z.getinfo(APK).file_size,"APK metadata mismatch")
        dest.mkdir(parents=True,exist_ok=False)
        target=dest/APK
        with z.open(APK) as src,target.open("xb") as out: shutil.copyfileobj(src,out)
        with target.open("rb") as f: require(hashlib.file_digest(f,"sha256").hexdigest()==meta["sha256"],"APK digest mismatch")
        (dest/IDENTITY).write_text(json.dumps(meta,separators=(",",":")))

def gh_json(path):
    r=subprocess.run(["gh","api",path],capture_output=True,check=True,timeout=45)
    require(len(r.stdout)<=1048576,"Oversized GitHub API response")
    return json.loads(r.stdout)

def download_zip(path,target,limit):
    # Stream to a restricted temporary file; never emit credential-related diagnostics.
    with subprocess.Popen(["gh","api",path],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL) as proc,target.open("xb") as f:
        used=0
        try:
            while data:=proc.stdout.read(1048576):
                used+=len(data)
                require(used<=limit,"Oversized archive")
                f.write(data)
            require(proc.wait(timeout=30)==0,"Artifact download failed")
        finally:
            if proc.poll() is None: proc.kill()
def main(run_arg,output):
    require(os.environ["GITHUB_REPOSITORY_ID"]==str(PUBLIC_ID) and os.environ["GITHUB_REF"]=="refs/heads/main","Wrong release repository or branch")
    require(re.fullmatch(r"[1-9][0-9]{0,19}",run_arg) is not None,"Invalid run ID")
    run_id=int(run_arg)
    os.environ.update(GH_HOST="github.com",GH_PROMPT_DISABLED="1",GH_DEBUG="")
    require(bool(os.environ.get("GH_TOKEN")),"Private artifact read token is unavailable")
    name=validate_repository(gh_json("repositories/"+str(SOURCE_ID)))
    root="repos/"+name
    run=gh_json(f"{root}/actions/runs/{run_id}");validate_run(run,run_id)
    a=validate_artifact(gh_json(f"{root}/actions/runs/{run_id}/artifacts?name={ARTIFACT}"),run_id)
    with tempfile.TemporaryDirectory() as t:
        archive=Path(t)/"artifact.zip"
        download_zip(f"{root}/actions/artifacts/{a['id']}/zip",archive,a["size_in_bytes"])
        unpack(archive,Path(output),a,run)
    print("Validated one private source artifact for this exact owner-approved build.")
if __name__=="__main__":
    try:main(*sys.argv[1:])
    except Exception:
        # Do not output GitHub responses, environment values, or untrusted text.
        raise SystemExit("Private artifact intake stopped safely; review run and artifact provenance.")
