import hashlib,json,pathlib,tempfile,unittest,copy
from unittest.mock import patch
import release_draft as m
tag="v2.2.0";commit="a"*40
def synthetic():
    names={"private-vault.apk":b"synthetic APK bytes","update.json":b"synthetic manifest"}
    return {"id":10,"tag_name":tag,"target_commitish":commit,"draft":True,"prerelease":False,"assets":[{"id":i+1,"name":n,"state":"uploaded","size":len(b),"digest":"sha256:"+hashlib.sha256(b).hexdigest(),"browser_download_url":f"https://github.com/{m.REPO}/releases/download/untagged-{'a'*20}/{n}"} for i,(n,b) in enumerate(names.items())]},names
class Tests(unittest.TestCase):
    def test_valid_draft(self):
        r,files=synthetic();m.validate_metadata(r,tag,commit,True,files,10)
        with tempfile.TemporaryDirectory() as t:
            p=pathlib.Path(t)
            for n,b in files.items():(p/n).write_bytes(b)
            m.match_files(r,p)
            (p/"private-vault.apk").write_bytes(b"changed")
            with self.assertRaises(ValueError):m.match_files(r,p)
    def test_different_release_id(self):
        r,files=synthetic()
        with self.assertRaises(ValueError):m.validate_metadata(r,tag,commit,True,files,99)
    def test_wrong_commit(self):
        r,files=synthetic()
        with self.assertRaises(ValueError):m.validate_metadata(r,tag,"b"*40,True,files)
    def test_wrong_url(self):
        r,files=synthetic();r["assets"][0]["browser_download_url"]="https://example.com/private-vault.apk"
        with self.assertRaises(ValueError):m.validate_metadata(r,tag,commit,True,files)
    def test_duplicate_asset(self):
        r,files=synthetic();r["assets"][1]=copy.copy(r["assets"][0])
        with self.assertRaises(ValueError):m.validate_metadata(r,tag,commit,True,files)
    def test_no_temporary_url_when_public(self):
        r,files=synthetic();r["draft"]=False
        with self.assertRaises(ValueError):m.validate_metadata(r,tag,commit,False,files)
    def test_monotonic(self):
        old={"versionName":"2.1.2","versionCode":8}
        m.monotonic({"versionName":"2.2.0","versionCode":9},old)
        for v in (dict(old),{"versionName":"2.2.0","versionCode":8},{"versionName":"2.0.0","versionCode":9}):
            with self.assertRaises(ValueError):m.monotonic(v,old)
    def test_website_must_match_before_promotion(self):
        expected={"versionName":"2.2.0","versionCode":9,"sha256":hashlib.sha256(b"expected").hexdigest(),"sizeBytes":8}
        class Fake:
            def __enter__(self):return self
            def __exit__(self,*_):pass
            def read(self,*_):return b"wrong"
        with patch.object(m,"manifest",return_value=expected),patch.object(m,"check_latest"),patch.object(m.urllib.request,"urlopen",return_value=Fake()),patch.object(m,"gh") as gh:
            with self.assertRaises(ValueError):m.promote(pathlib.Path("."),tag,"10")
            gh.assert_not_called()
if __name__=="__main__":unittest.main()
