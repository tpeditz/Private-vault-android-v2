#!/usr/bin/env python3
"""Stage exact verified draft bytes before release; no active version policy change."""
import os,sys,pathlib
from release_draft import CERT,guard,manifest,json_file,require
sys.path.insert(0,str(pathlib.Path(__file__).resolve().parent/"website"))
from stage_website_release import stage_verified_bytes
def main(root,verified):
    guard();require(__debug__,"Python safety checks disabled")
    m=manifest(root);identity=json_file(verified)
    fields=("applicationId","versionName","versionCode","sha256","sizeBytes","apkUrl","signingCertSha256")
    claim={k:m[k] for k in fields};claim["signingCertSha256"]=claim["signingCertSha256"].replace(":","").lower()
    require(claim["signingCertSha256"]==CERT and identity==claim,"Independent APK verification mismatch")
    token=os.environ.pop("CLOUDFLARE_API_TOKEN","");require(bool(token),"Website credential unavailable")
    stage_verified_bytes(token,(root/"private-vault.apk").read_bytes(),m["sha256"],m["sizeBytes"])
if __name__=="__main__":
    try:main(*map(pathlib.Path,sys.argv[1:]))
    except Exception:raise SystemExit("Website stage stopped safely; GitHub draft has not been promoted. Check previous production download before retry.")
