import unittest,json,pathlib,copy
from publish_legacy_mirror import expected,verify_inventory
class Tests(unittest.TestCase):
 def setUp(self):
  self.items=json.loads((pathlib.Path(__file__).parent/"legacy-inventory.json").read_text())
  self.rows=[{"tag_name":i["tag"],"draft":True,"prerelease":False,"assets":[{"name":n,"size":s,"digest":d,"state":"uploaded"} for n,(s,d) in expected(i).items()]} for i in self.items]
 def test_exact(self): self.assertEqual(len(verify_inventory(self.items,self.rows)),7)
 def test_already_published(self):
  self.rows[0]["draft"]=False
  self.assertEqual(len(verify_inventory(self.items,self.rows)),7)
 def test_wrong_digest(self):
  self.rows[-1]["assets"][0]["digest"]="sha256:"+"0"*64
  with self.assertRaises(AssertionError):verify_inventory(self.items,self.rows)
 def test_missing(self):
  with self.assertRaises(AssertionError):verify_inventory(self.items,self.rows[:-1])
 def test_duplicate(self):
  with self.assertRaises(AssertionError):verify_inventory(self.items,self.rows+[copy.deepcopy(self.rows[0])])
 def test_prerelease(self):
  self.rows[0]["prerelease"]=True
  with self.assertRaises(AssertionError):verify_inventory(self.items,self.rows)
 def test_unrelated_asset(self):
  self.rows[0]["assets"].append({"name":"source.zip","size":1,"digest":"sha256:bad","state":"uploaded"})
  with self.assertRaises(AssertionError):verify_inventory(self.items,self.rows)
