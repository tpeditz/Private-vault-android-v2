import json, os, pathlib, tempfile, unittest
from unittest.mock import patch
import stage_legacy_drafts as m
ROOT=pathlib.Path(__file__).parent
INV=ROOT/"legacy-inventory.json"
ROWS=json.loads(INV.read_text())
ENV={"GITHUB_REPOSITORY":m.DEST,"GITHUB_REF":"refs/heads/main","GITHUB_SHA":"1"*40}

def releases():
    return [{"tag_name":r["tag"],"draft":True,"prerelease":False,"assets":[{"name":"original-apk-verification.json" if a["name"]=="apk-verification.json" else a["name"],"size":a["size"],"digest":"sha256:"+a["sha256"],"state":"uploaded"} for a in r["assets"]]} for r in ROWS]

class SafeMirrorTests(unittest.TestCase):
    def test_existing_exact_drafts_are_idempotent(self):
        with patch.dict(os.environ,ENV),patch.object(m,"api",return_value=releases()),patch.object(m,"gh") as gh:
            m.run(INV,ROOT)
            gh.assert_not_called()
    def test_existing_public_release_stops(self):
        r=releases();r[0]["draft"]=False
        with patch.dict(os.environ,ENV),patch.object(m,"api",return_value=r),patch.object(m,"gh") as gh:
            with self.assertRaises(AssertionError):m.run(INV,ROOT)
            gh.assert_not_called()
    def test_different_digest_stops_before_mutation(self):
        r=releases();r[-1]["assets"][0]["digest"]="sha256:"+"0"*64
        with patch.dict(os.environ,ENV),patch.object(m,"api",return_value=r),patch.object(m,"gh") as gh:
            with self.assertRaises(AssertionError):m.run(INV,ROOT)
            gh.assert_not_called()
    def test_wrong_repository_stops(self):
        with patch.dict(os.environ,{**ENV,"GITHUB_REPOSITORY":"tpeditz/Private-vault-android-v2"}),patch.object(m,"api") as api:
            with self.assertRaises(AssertionError):m.run(INV,ROOT)
            api.assert_not_called()
    def test_wrong_branch_stops(self):
        with patch.dict(os.environ,{**ENV,"GITHUB_REF":"refs/heads/other"}),patch.object(m,"api") as api:
            with self.assertRaises(AssertionError):m.run(INV,ROOT)
            api.assert_not_called()
    def test_unrelated_release_stops(self):
        r=releases()+[{"tag_name":"v99.0.0"}]
        with patch.dict(os.environ,ENV),patch.object(m,"api",return_value=r),patch.object(m,"gh") as gh:
            with self.assertRaises(AssertionError):m.run(INV,ROOT)
            gh.assert_not_called()
if __name__=="__main__":unittest.main()
