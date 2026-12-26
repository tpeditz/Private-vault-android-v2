#!/usr/bin/env python3
"""Read-only post-switch verification. No deployment or APK publication."""
import datetime, hashlib, json, os, pathlib, re, subprocess, sys, urllib.parse, urllib.request
REPO="tpeditz/Private-vault-android-v2"
PUBLIC_ID=1446021475
SOURCE_ID=1469699225
OWNER_ID=131423217
APP="com.tpeditz.privatevault.v2"
CERT="3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
APK_SHA="f46dcbe17796c9aa3ac63fddd66b551da8583bb954bbf51b55b52f1da796d26f"
APK_SIZE=4614878
TAG="v2.1.2"
MANIFEST_SHA="4d10e4a0d74c2a693b895444309052e0a92dda0a9f35f016bf43e6d2d810e6d7"
RECEIPT_SHA="9c468f1bdec8347ca68008d0da9d993d1fa5319148c0e5518d4b5e68362b5d36"
PUBLIC_KEY="sb_publishable_-9CyCkZpssMM_PJt2q3PYw_ybXtYnA_"
BASE=f"https://github.com/{REPO}/releases/download/{TAG}/"
WEBSITE="https://tpvault.pages.dev"
def require(ok,reason):
    if not ok:raise ValueError(reason)
def request(url,limit,headers=None):
    req=urllib.request.Request(url,headers={"User-Agent":"PrivateVault-Cutover-Audit",**(headers or {})})
    with urllib.request.urlopen(req,timeout=90) as r:
        data=r.read(limit+1)
    require(len(data)<=limit,"Response exceeded expected bounds")
    return data
def api(url,headers=None):return json.loads(request(url,1048576,headers))
def digest(b):return hashlib.sha256(b).hexdigest()
def guard():
    require(os.environ["GITHUB_REPOSITORY_ID"]==str(PUBLIC_ID) and os.environ["GITHUB_REPOSITORY"]==REPO and os.environ["GITHUB_REF"]=="refs/heads/main","Public release repository has not taken the canonical name")
def validate_public_release(repo,r):
    require(repo["id"]==PUBLIC_ID and not repo["private"] and repo["owner"]["id"]==OWNER_ID,"Wrong canonical repository")
    require(r["tag_name"]==TAG and r["draft"] is False and r["prerelease"] is False,"Existing stable version not latest")
    expected={"private-vault.apk":(APK_SIZE,APK_SHA),"update.json":(704,MANIFEST_SHA),"original-apk-verification.json":(823,RECEIPT_SHA)}
    names=set(expected)|{"apk-verification.json"}
    require(len(r["assets"])==len(names) and {a["name"] for a in r["assets"]}==names,"Existing asset list differs")
    for a in r["assets"]:
        require(a["state"]=="uploaded" and a["browser_download_url"]==BASE+a["name"] and type(a["id"]) is int and a["id"]>0,"Asset locator or ID invalid")
        require(a["size"]>0 and re.fullmatch(r"sha256:[a-f0-9]{64}",a["digest"]) is not None,"Invalid asset metadata")
        if a["name"] in expected:
            size,sha=expected[a["name"]];require(a["size"]==size and a["digest"]=="sha256:"+sha,"Existing asset bytes changed")
        else:require(a["size"]<=8192,"Receipt too large")
    return {a["name"]:a for a in r["assets"]}
def validate_claim(old,new,asset_id):
    a=json.loads(old["payload"]);b=json.loads(new["payload"])
    require(set(old)==set(new)=={"payload","signature"} and set(a)==set(b),"Receipt schema changed")
    require(all(a[k]==b[k] for k in a if k not in ("assetId","verifiedAt")),"Unexpected receipt claim change")
    require(b["assetId"]==asset_id and b["assetId"]!=a["assetId"] and type(b["verifiedAt"]) is int and b["verifiedAt"]>=a["verifiedAt"],"New receipt does not bind mirror asset")
    require(b["repository"]==REPO and b["apkUrl"]==BASE+"private-vault.apk" and b["sha256"]==APK_SHA and b["signingCertSha256"]==CERT and b["applicationId"]==APP and b["versionName"]==TAG[1:] and b["versionCode"]==8 and b["sizeBytes"]==APK_SIZE,"Receipt identity mismatch")
def policy():
    fields="version_name,version_code,channel,state,rollout_percent,manifest_url,apk_sha256,apk_size_bytes,signing_cert_sha256,verified_at,available_from,available_until,activation_pending"
    query=urllib.parse.urlencode({"select":fields,"channel":"eq.stable","state":"eq.published","order":"version_code.desc","limit":"2"})
    rows=api("https://lszjacrrqthhdapzvjok.supabase.co/rest/v1/releases?"+query,{"apikey":PUBLIC_KEY,"Accept":"application/json","Cache-Control":"no-cache"})
    require(isinstance(rows,list) and len(rows)==1,"No unique published stable policy")
    r=rows[0]
    expected={"version_name":"2.1.2","version_code":8,"channel":"stable","state":"published","rollout_percent":100,"manifest_url":BASE+"update.json","apk_sha256":APK_SHA,"apk_size_bytes":APK_SIZE,"signing_cert_sha256":CERT,"activation_pending":False}
    require(all(r[k]==v for k,v in expected.items()),"Published policy differs from existing v2.1.2")
    now=datetime.datetime.now(datetime.timezone.utc)
    parse=lambda x:datetime.datetime.fromisoformat(x.replace("Z","+00:00"))
    require(parse(r["verified_at"])<=now and parse(r["available_from"])<=now and (r["available_until"] is None or parse(r["available_until"])>now),"Policy availability invalid")
def public():
    repo=api("https://api.github.com/repos/"+REPO)
    release=api("https://api.github.com/repos/"+REPO+"/releases/latest")
    assets=validate_public_release(repo,release)
    raw={}
    for name,a in assets.items():
        raw[name]=request(BASE+name,a["size"]);require(len(raw[name])==a["size"] and "sha256:"+digest(raw[name])==a["digest"],"Public asset download mismatch")
    validate_claim(json.loads(raw["original-apk-verification.json"]),json.loads(raw["apk-verification.json"]),assets["private-vault.apk"]["id"])
    policy()
    site=request(WEBSITE+"/downloads/"+APK_SHA+"/private-vault.apk",APK_SIZE)
    require(len(site)==APK_SIZE and digest(site)==APK_SHA,"Cloudflare website download differs")
    pathlib.Path("cutover-receipt.json").write_bytes(raw["apk-verification.json"])
    print("Canonical public repository, exact existing APK, OTA metadata, published server policy and website download verified.")
def gh_json(path):
    r=subprocess.run(["gh","api",path],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,check=True,timeout=45)
    require(len(r.stdout)<=1048576,"GitHub response too large")
    return json.loads(r.stdout)
def source():
    require(bool(os.environ.get("GH_TOKEN")),"Private build access token missing")
    os.environ.update(GH_HOST="github.com",GH_PROMPT_DISABLED="1",GH_DEBUG="")
    account=gh_json("user");require(account["id"]==OWNER_ID,"Build reader account mismatch")
    repo=gh_json("repositories/"+str(SOURCE_ID))
    require(repo["id"]==SOURCE_ID and repo["owner"]["id"]==OWNER_ID and repo["private"] is True and repo["full_name"]=="tpeditz/Private-vault-source-live","Original source is not private at expected location")
    workflow=gh_json("repos/"+repo["full_name"]+"/actions/workflows/build-private-release.yml")
    require(workflow["path"]==".github/workflows/build-private-release.yml" and workflow["state"]=="active","Private build workflow unavailable")
    runs=gh_json("repos/"+repo["full_name"]+"/actions/runs?per_page=1")
    require(isinstance(runs["workflow_runs"],list),"Workflow-read access unavailable")
    print("Read-only credential authenticated and can read Actions on the exact private source repository.")
def website():
    token=os.environ.get("CLOUDFLARE_API_TOKEN")
    require(bool(token),"Missing website credential")
    p=api("https://api.cloudflare.com/client/v4/accounts/08b52f9d4fbaf75f7bba4c2d4a77d5ec/pages/projects/tpvault",{"Authorization":"Bearer "+token})
    require(p["success"] is True and p["result"]["name"]=="tpvault","Website credential rejected")
    print("Migrated Cloudflare credential authenticated for the existing project; no deployment.")
if __name__=="__main__":
    try:
        guard();{"public":public,"source":source,"website":website}[sys.argv[1]]()
    except Exception:
        raise SystemExit("Cutover verification stopped safely. No releases, credentials, website, or policies were modified.")
