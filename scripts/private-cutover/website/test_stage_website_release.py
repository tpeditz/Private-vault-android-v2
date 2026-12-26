import unittest, hashlib
from stage_website_release import chunk_record,add_asset,multipart
class Tests(unittest.TestCase):
 def test_split_reassemble(self):
  d=b"x"*(2*1024*1024+17);r,p=chunk_record(d)
  self.assertEqual(r["size"],len(d));self.assertEqual(b"".join(p),d)
 def test_immutable_path(self):
  f={};u={};add_asset(f,u,"/a",b"good","application/octet-stream")
  with self.assertRaises(RuntimeError):add_asset(f,u,"/a",b"bad","application/octet-stream")
 def test_multipart(self):
  b,t=multipart([("manifest","{}","manifest","application/json")]);self.assertIn(b"{}",b);self.assertIn("boundary=",t)
