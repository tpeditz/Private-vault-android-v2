#!/usr/bin/env python3
"""Stage public signed APKs on the existing Pages project without replacing site design."""
import argparse, base64, hashlib, json, os, pathlib, re, subprocess, time, urllib.error, urllib.request, uuid
CF="https://api.cloudflare.com/client/v4"
ACCOUNT="08b52f9d4fbaf75f7bba4c2d4a77d5ec"
BASE=f"/accounts/{ACCOUNT}/pages/projects/tpvault"
PUBLIC="tpeditz/Private-vault-android-v2"
ORIGIN="https://tpvault.pages.dev"
CERT="3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770"
APK_HASH="f46dcbe17796c9aa3ac63fddd66b551da8583bb954bbf51b55b52f1da796d26f"
BOOT={APK_HASH:{"size":4614878,"parts":[2097152,2097152,420574]}}
MAX=25*1024*1024
ROOT=pathlib.Path(__file__).resolve().parent

def checkpoint(label):
    print(label,flush=True)

def request(url,headers=None,body=None,limit=32*1024*1024,timeout=60):
    headers={"User-Agent":"PrivateVault-Website-Stage",**(headers or {})}
    with urllib.request.urlopen(urllib.request.Request(url,headers=headers,data=body),timeout=timeout) as r:
        b=r.read(limit+1)
        if len(b)>limit:raise RuntimeError("response exceeded bound")
        return b

def api(path,token,body=None,ctype="application/json"):
    payload=None if body is None else (json.dumps(body).encode() if ctype=="application/json" else body)
    response=json.loads(request(CF+path,{"Authorization":"Bearer "+token,"Content-Type":ctype},payload,limit=8*1024*1024))
    if not response.get("success"):raise RuntimeError("Cloudflare operation failed")
    return response["result"]

def metadata():
    checkpoint("Checking public GitHub release metadata")
    r=json.loads(request("https://api.github.com/repos/"+PUBLIC+"/releases/latest",{"Accept":"application/vnd.github+json","User-Agent":"PrivateVault-Website-Stage"},limit=524288))
    tag=r.get("tag_name")
    assert re.fullmatch(r"v[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}",tag or "") and not r["draft"] and not r["prerelease"]
    assets=[a for a in r["assets"] if a["name"]=="private-vault.apk"]
    assert len(assets)==1
    a=assets[0];digest=a["digest"];size=a["size"]
    url=f"https://github.com/{PUBLIC}/releases/download/{tag}/private-vault.apk"
    assert a["browser_download_url"]==url and a["state"]=="uploaded" and re.fullmatch("sha256:[a-f0-9]{64}",digest) and 0<size<=MAX
    checkpoint("Checking public OTA manifest")
    m=json.loads(request(url.replace("private-vault.apk","update.json"),limit=262144))
    assert m["apkUrl"]==url and m["sha256"]==digest[7:] and m["sizeBytes"]==size and m["versionName"]==tag[1:] and m["applicationId"]=="com.tpeditz.privatevault.v2" and m["signingCertSha256"].lower().replace(":","")==CERT
    assert type(m["versionCode"]) is int and m["versionCode"]>0
    return url,digest[7:],size,m["versionName"],m["versionCode"]

def verify_download(url,digest,size):
    b=request(url,limit=size)
    assert len(b)==size and hashlib.sha256(b).hexdigest()==digest
    return b

def multipart(fields):
    boundary="pv-"+uuid.uuid4().hex
    data=[]
    for name,value,filename,mime in fields:
        disposition='Content-Disposition: form-data; name="'+name+'"'
        if filename:disposition+='; filename="'+filename+'"'
        data.extend([("--"+boundary+"\r\n"+disposition+"\r\n"+("Content-Type: "+mime+"\r\n" if mime else "")+"\r\n").encode(),value.encode() if isinstance(value,str) else value,b"\r\n"])
    data.append(("--"+boundary+"--\r\n").encode())
    return b"".join(data),"multipart/form-data; boundary="+boundary

def deployment(token,manifest,parts,branch):
    worker=(ROOT/"website-static-download-worker.mjs").read_text().replace("export async function ","async function ")+"\nconst manifest=Object.freeze("+json.dumps(parts)+");\nexport default {fetch(request,env){return handleDownload(request,env,manifest);}};"
    routes=json.dumps({"version":1,"include":["/downloads/*"],"exclude":["/downloads/parts/*","/downloads/latest/*"]})
    fields=[("manifest",json.dumps(manifest),None,None),("branch",branch,None,None),("commit_message","Stage verified public Android release",None,None),("_headers",(ROOT/"_headers").read_text(),"_headers","text/plain"),("_redirects",(ROOT/"_redirects").read_text(),"_redirects","text/plain"),("_worker.js",worker,"_worker.js","application/javascript+module"),("_routes.json",routes,"_routes.json","application/json")]
    body,ctype=multipart(fields)
    d=api(BASE+"/deployments",token,body,ctype)
    for _ in range(60):
        status=api(BASE+"/deployments/"+d["id"],token)
        stage=status.get("latest_stage",{})
        if stage.get("status")=="success" and stage.get("name")=="deploy":return status
        if stage.get("status") in ("failure","canceled"):raise RuntimeError("Deployment failed")
        time.sleep(5)
    raise RuntimeError("Deployment timed out")
def chunk_record(data):
    pieces=[data[i:i+2*1024*1024] for i in range(0,len(data),2*1024*1024)]
    return {"size":len(data),"parts":list(map(len,pieces))},pieces
def add_asset(files,uploads,path,data,mime):
    key=hashlib.sha256(data).hexdigest()[:32]
    if path in files and files[path]!=key:raise RuntimeError("Immutable download path already differs")
    files[path]=key
    uploads[key]={"key":key,"base64":True,"metadata":{"contentType":mime},"value":base64.b64encode(data).decode()}
def stage(token,apk_path,verify_only=False):
    url,digest,size,version,code=metadata()
    checkpoint("Checking signed APK byte count and digest")
    data=verify_download(url,digest,size)
    apk_path.write_bytes(data)
    # Official Android SDK verification, not merely a digest comparison.
    checkpoint("Checking official APK signing certificate and package identity")
    output=subprocess.check_output([str(pathlib.Path(os.environ["ANDROID_HOME"])/"build-tools/36.1.0/apksigner"),"verify","--print-certs",str(apk_path)],text=True)
    signers=re.findall(r"Signer #\d+ certificate SHA-256 digest: ([a-fA-F0-9]{64})",output)
    assert [s.lower() for s in signers]==[CERT]
    badging=subprocess.check_output([str(pathlib.Path(os.environ["ANDROID_HOME"])/"build-tools/36.1.0/aapt2"),"dump","badging",str(apk_path)],text=True)
    assert f"package: name='com.tpeditz.privatevault.v2' versionCode='{code}' versionName='{version}'" in badging and "application-debuggable" not in badging
    return stage_verified_bytes(token,data,digest,size,verify_only)

def stage_verified_bytes(token,data,digest,size,verify_only=False):
    # Call only after the signed APK was independently inspected and its bytes
    # matched the verified identity. The website continues to use admin policy
    # as the authoritative active-version selector.
    assert re.fullmatch(r"[a-f0-9]{64}",digest) and 0<size<=MAX and len(data)==size and hashlib.sha256(data).hexdigest()==digest
    checkpoint("Checking existing Cloudflare Pages credential")
    project=api(BASE,token);prior=project["canonical_deployment"]
    checkpoint("Checking current production deployment manifest")
    current=api(BASE+"/deployments/"+prior["id"],token)
    files=dict(current["files"])
    path="/downloads/"+digest+"/private-vault.apk"
    # Current deployment already has the correct file: do not rewrite the website.
    checkpoint("Checking direct live website APK")
    try:
        verify_download(ORIGIN+path,digest,size)
    except Exception:
        if verify_only:raise RuntimeError("Latest APK not staged")
    else:
        print("Cloudflare credential and direct live APK verified; no changes needed.")
        return
    if verify_only:raise RuntimeError("Verification-only mode")
    parts=dict(BOOT)
    index="/downloads/parts-index.json"
    if index in files:
        parts=json.loads(request(current["url"]+index,limit=262144))
        assert isinstance(parts,dict) and len(parts)<=100
    record,pieces=chunk_record(data)
    for h,r in parts.items():
        assert re.fullmatch("[a-f0-9]{64}",h) and r["size"]==sum(r["parts"]) and 0<r["size"]<=MAX and 0<len(r["parts"])<=32
        assert all(0<n<=2*1024*1024 for n in r["parts"])
        assert all(f"/downloads/parts/{h}/part-{i}.bin" in files for i in range(len(r["parts"])))
    assert digest not in parts or parts[digest]==record
    parts[digest]=record
    uploads={}
    for i,piece in enumerate(pieces):add_asset(files,uploads,f"/downloads/parts/{digest}/part-{i}.bin",piece,"application/octet-stream")
    # Index is mutable, unlike hash-named APK chunks.
    files.pop(index,None)
    add_asset(files,uploads,index,json.dumps(parts,sort_keys=True).encode(),"application/json")
    jwt=api(BASE+"/upload-token",token)["jwt"]
    missing=api("/pages/assets/check-missing",jwt,{"hashes":list(files.values())})
    if any(k not in uploads for k in missing):raise RuntimeError("A prior website asset is missing")
    for key in missing:api("/pages/assets/upload",jwt,[uploads[key]])
    api("/pages/assets/upsert-hashes",jwt,{"hashes":list(files.values())})
    preview=deployment(token,files,parts,"website-release-preview")
    assert preview["environment"]=="preview"
    verify_download(preview["url"]+path,digest,size)
    assert api(BASE,token)["canonical_deployment"]["id"]==prior["id"]
    prod=deployment(token,files,parts,project["production_branch"])
    assert prod["environment"]=="production"
    try:verify_download(ORIGIN+path,digest,size)
    except Exception:
        if api(BASE,token)["canonical_deployment"]["id"]==prod["id"]:
            api(BASE+"/deployments/"+prior["id"]+"/rollback",token,{})
        raise
    print("Website staged verified APK, preserving previous files. Admin publish remains authoritative.")
if __name__=="__main__":
    if not __debug__:raise SystemExit("Assertions required")
    parser=argparse.ArgumentParser();parser.add_argument("--verify-only",action="store_true");parser.add_argument("--apk",type=pathlib.Path,required=True);args=parser.parse_args()
    try:stage(os.environ["CLOUDFLARE_API_TOKEN"],args.apk,args.verify_only)
    except Exception as exc:
        # Only allowlisted static error labels/status codes: never exception content.
        if isinstance(exc,urllib.error.HTTPError):
            checkpoint(f"HTTP response status: {int(exc.code)}")
        elif isinstance(exc,urllib.error.URLError):
            checkpoint("Request transport failure")
        elif isinstance(exc,AssertionError):
            checkpoint("Precondition failed")
        raise SystemExit("Website stage failed safely; inspect authenticated deployment and verify the previous website.")
