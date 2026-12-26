import copy,json,pathlib,unittest,importlib.util
p=pathlib.Path(__file__).with_name("verify-cutover.py")
s=importlib.util.spec_from_file_location("verify_cutover",p);m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
def synthetic():
    repo={"id":m.PUBLIC_ID,"private":False,"owner":{"id":m.OWNER_ID}}
    manifest={"private-vault.apk":(m.APK_SIZE,m.APK_SHA),"update.json":(704,m.MANIFEST_SHA),"original-apk-verification.json":(823,m.RECEIPT_SHA),"apk-verification.json":(823,"a"*64)}
    release={"tag_name":m.TAG,"draft":False,"prerelease":False,"assets":[{"id":i+1,"name":n,"state":"uploaded","size":sz,"digest":"sha256:"+digest,"browser_download_url":m.BASE+n} for i,(n,(sz,digest)) in enumerate(manifest.items())]}
    return repo,release
class Tests(unittest.TestCase):
    def test_release(self):
        r,v=synthetic();self.assertEqual(len(m.validate_public_release(r,v)),4)
    def test_wrong_repo(self):
        r,v=synthetic()
        with self.assertRaises(ValueError):m.validate_public_release(dict(r,id=m.SOURCE_ID),v)
    def test_different_asset(self):
        r,v=synthetic();v["assets"][0]["digest"]="sha256:"+"b"*64
        with self.assertRaises(ValueError):m.validate_public_release(r,v)
    def test_wrong_url(self):
        r,v=synthetic();v["assets"][1]["browser_download_url"]="https://example.com/update.json"
        with self.assertRaises(ValueError):m.validate_public_release(r,v)
    def test_unchanged_release_claims(self):
        a=json.loads((p.parent.parent/"original-receipt.json").read_text())
        old=json.loads(a["payload"]);new={**old,"assetId":old["assetId"]+1,"verifiedAt":old["verifiedAt"]+100}
        b={**a,"payload":json.dumps(new)}
        m.validate_claim(a,b,new["assetId"])
        new["sha256"]="a"*64;b["payload"]=json.dumps(new)
        with self.assertRaises(ValueError):m.validate_claim(a,b,new["assetId"])
if __name__=="__main__":unittest.main()
