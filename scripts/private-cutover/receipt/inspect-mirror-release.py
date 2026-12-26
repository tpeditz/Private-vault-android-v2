"""Only the already public, byte-pinned v2.1.2 release is eligible for migration."""
import os,sys,json,hashlib,pathlib,urllib.request
REPOS={"tpeditz/Private-vault-updates","tpeditz/Private-vault-android-v2"}
ASSETS={
 "private-vault.apk":(4614878,"f46dcbe17796c9aa3ac63fddd66b551da8583bb954bbf51b55b52f1da796d26f"),
 "update.json":(704,"4d10e4a0d74c2a693b895444309052e0a92dda0a9f35f016bf43e6d2d810e6d7"),
 "original-apk-verification.json":(823,"9c468f1bdec8347ca68008d0da9d993d1fa5319148c0e5518d4b5e68362b5d36")
}
def repo():
 r=os.environ["GITHUB_REPOSITORY"]
 assert os.environ["GITHUB_REPOSITORY_ID"]=="1446021475" and os.environ["GITHUB_REF"]=="refs/heads/main" and r in REPOS
 return r
def validate_release(r, name, expected=ASSETS):
 assert r["tag_name"]=="v2.1.2" and not r["draft"] and not r["prerelease"]
 assert len(r["assets"])==len(expected) and {a["name"] for a in r["assets"]}==set(expected)
 for a in r["assets"]:
  n=a["name"];size,digest=expected[n]
  assert a["state"]=="uploaded" and a["size"]==size and a["digest"]=="sha256:"+digest
  assert type(a["id"]) is int and a["id"]>0
  assert a["browser_download_url"]==f"https://github.com/{name}/releases/download/v2.1.2/{n}"
 return next(a["id"] for a in r["assets"] if a["name"]=="private-vault.apk")
def download(url,expected,path):
 size,digest=expected
 with urllib.request.urlopen(urllib.request.Request(url,headers={"User-Agent":"PrivateVault-Receipt-Cutover"}),timeout=60) as r:
  assert r.status==200; raw=r.read(size+1)
 assert len(raw)==size and hashlib.sha256(raw).hexdigest()==digest
 path.write_bytes(raw)
def main():
 name=repo();meta=pathlib.Path(sys.argv[1]);out=pathlib.Path(sys.argv[2]);out.mkdir(parents=True,exist_ok=True)
 r=json.loads(meta.read_text()); asset=validate_release(r,name)
 for n,expected in ASSETS.items():
  download(f"https://github.com/{name}/releases/download/v2.1.2/{n}",expected,out/n)
 (out/"mirror-asset-id.txt").write_text(str(asset))
 print("All existing mirror bytes match the original release; no new APK generated.")
if __name__=="__main__":main()
