"""Promote verified copies only; never build, sign, overwrite or modify original releases."""
import argparse, hashlib, json, os, pathlib, subprocess, urllib.request

DEST="tpeditz/Private-vault-updates"
CURRENT="v2.1.2"
def gh(*args):
    return subprocess.check_output(["gh",*args],text=True)
def releases():
    return json.loads(gh("api",f"repos/{DEST}/releases?per_page=100"))
def expected(item):
    return {("original-apk-verification.json" if a["name"]=="apk-verification.json" else a["name"]):(a["size"],"sha256:"+a["sha256"]) for a in item["assets"]}
def verify_inventory(items, actual):
    assert len(items)==7 and {i["tag"] for i in items}=={"v2.0.1","v2.0.2","v2.0.3","v2.0.4","v2.1.0","v2.1.1","v2.1.2"}
    assert len(actual)==len(items) and len({r["tag_name"] for r in actual})==len(items)
    by_tag={r["tag_name"]:r for r in actual}
    assert set(by_tag)=={i["tag"] for i in items}
    for item in items:
        r=by_tag[item["tag"]]
        assert r["prerelease"] is False
        assert isinstance(r["draft"],bool)
        assert len(r["assets"])==len(expected(item))
        assert all(a["state"]=="uploaded" for a in r["assets"])
        assert {a["name"]:(a["size"],a["digest"]) for a in r["assets"]}==expected(item),item["tag"]
    return by_tag
def public_verify(item):
    for name,(size,digest) in expected(item).items():
        # Public, canonical, versioned links. No authentication token is sent.
        url=f"https://github.com/{DEST}/releases/download/{item['tag']}/{name}"
        with urllib.request.urlopen(urllib.request.Request(url,headers={"User-Agent":"PrivateVault-Release-Verification"}),timeout=60) as r:
            assert r.status==200
            h=hashlib.sha256()
            remaining=size
            while True:
                b=r.read(min(65536,remaining+1))
                if not b:break
                remaining-=len(b)
                assert remaining>=0
                h.update(b)
            assert remaining==0 and "sha256:"+h.hexdigest()==digest
def run(items):
    assert os.environ.get("GITHUB_REPOSITORY")==DEST and os.environ.get("GITHUB_REF")=="refs/heads/main"
    actual=verify_inventory(items,releases())
    for item in sorted(items,key=lambda x:tuple(map(int,x["tag"][1:].split(".")))):
        t=item["tag"]
        if actual[t]["draft"]:
            gh("release","edit",t,"--repo",DEST,"--draft=false","--latest="+("true" if t==CURRENT else "false"),"--title",f"Private Vault {t[1:]}")
        # Stop on the first failed public verification; original repo is unaffected.
        public_verify(item)
        print(f"Public release bytes verified: {t}",flush=True)
    final=verify_inventory(items,releases())
    assert all(not r["draft"] for r in final.values())
    latest=json.loads(gh("api",f"repos/{DEST}/releases/latest"))
    assert latest["tag_name"]==CURRENT
    print("All seven public copies verified; current latest is v2.1.2; original repository unchanged.")
if __name__=="__main__":
    if not __debug__:raise SystemExit("Assertions must be enabled")
    p=argparse.ArgumentParser();p.add_argument("--inventory",type=pathlib.Path,required=True);a=p.parse_args()
    run(json.loads(a.inventory.read_text()))
