"""Copy vetted production files into private draft releases. No clobber/publish."""
import argparse, json, os, pathlib, subprocess

DEST="tpeditz/Private-vault-updates"
def gh(*args):
    return subprocess.check_output(["gh",*args],text=True)
def api(*args):
    return json.loads(gh("api",*args))
def digest_assets(release):
    assert release["draft"] is True and release["prerelease"] is False
    return {a["name"]: (a["size"],a["digest"]) for a in release["assets"] if a["state"]=="uploaded"}
def run(inventory,root):
    assert os.environ.get("GITHUB_REPOSITORY")==DEST and os.environ.get("GITHUB_REF")=="refs/heads/main"
    items=json.loads(inventory.read_text())
    existing=api(f"repos/{DEST}/releases?per_page=100")
    # Reject ANY unrelated release or incomplete prior copy; never overwrite.
    by_tag={r["tag_name"]:r for r in existing}
    assert len(existing)==len(by_tag) and set(by_tag).issubset({r["tag"] for r in items})
    def expected(item):
        return {("original-apk-verification.json" if a["name"]=="apk-verification.json" else a["name"]):(a["size"],"sha256:"+a["sha256"]) for a in item["assets"]}
    for item in items:
        t=item["tag"]
        if t in by_tag: assert digest_assets(by_tag[t])==expected(item),f"Existing draft mismatch: {t}; stop for review"
    for item in sorted(items,key=lambda x:tuple(map(int,x["tag"][1:].split(".")))):
        t=item["tag"]
        if t in by_tag:
            print(f"Existing exact draft verified: {t}");continue
        d=root/t
        assets=[str(d/"private-vault.apk"),str(d/"update.json")]
        if (d/"apk-verification.json").is_file():
            # Asset IDs and repository bindings change. The old receipt is evidence ONLY.
            p=d/"original-apk-verification.json"
            p.write_bytes((d/"apk-verification.json").read_bytes())
            assets.append(str(p))
        gh("release","create",t,*assets,"--repo",DEST,"--target",os.environ["GITHUB_SHA"],"--draft","--latest=false","--title",f"Private Vault {t[1:]} (migration copy)","--notes-file",str(d/"mirror-notes.txt"))
        # Authenticated release list is authoritative for drafts.
        found=[r for r in api(f"repos/{DEST}/releases?per_page=100") if r["tag_name"]==t]
        assert len(found)==1 and digest_assets(found[0])==expected(item),f"Draft verification failed: {t}"
        print(f"Verified draft copy: {t}",flush=True)
    print("All copies remain drafts; original live repository remains unchanged.")
if __name__=="__main__":
    if not __debug__:raise SystemExit("Assertions must be enabled")
    p=argparse.ArgumentParser();p.add_argument("--inventory",type=pathlib.Path,required=True);p.add_argument("--root",type=pathlib.Path,required=True)
    a=p.parse_args();run(a.inventory,a.root)
