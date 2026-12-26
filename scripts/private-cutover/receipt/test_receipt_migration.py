import importlib.util, pathlib, unittest, copy
p=pathlib.Path(__file__).with_name("inspect-mirror-release.py")
s=importlib.util.spec_from_file_location("inspect_mirror_release",p)
m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
repo="tpeditz/Private-vault-updates"
def fixture():
 return {"tag_name":"v2.1.2","draft":False,"prerelease":False,"assets":[{"name":n,"size":sz,"digest":"sha256:"+d,"id":i+1,"state":"uploaded","browser_download_url":f"https://github.com/{repo}/releases/download/v2.1.2/{n}"} for i,(n,(sz,d)) in enumerate(m.ASSETS.items())]}
class Test(unittest.TestCase):
 def test_expected(self): self.assertEqual(m.validate_release(fixture(),repo),1)
 def test_wrong_digest(self):
  r=fixture();r["assets"][0]["digest"]="sha256:"+"0"*64
  with self.assertRaises(AssertionError):m.validate_release(r,repo)
 def test_wrong_url(self):
  r=fixture();r["assets"][0]["browser_download_url"]="https://example.com/private-vault.apk"
  with self.assertRaises(AssertionError):m.validate_release(r,repo)
 def test_existing_receipt_no_overwrite(self):
  r=fixture();r["assets"].append(copy.copy(r["assets"][0]))
  with self.assertRaises(AssertionError):m.validate_release(r,repo)
if __name__=="__main__":unittest.main()
