import copy,hashlib,json,pathlib,tempfile,unittest,zipfile
import importlib.util
p=pathlib.Path(__file__).with_name("fetch-private-artifact.py")
s=importlib.util.spec_from_file_location("intake",p)
m=importlib.util.module_from_spec(s);s.loader.exec_module(m)
rid=101;sha="a"*40
repo={"id":m.SOURCE_ID,"private":True,"owner":{"id":m.OWNER_ID,"login":m.OWNER},"full_name":"tpeditz/Private-vault-source-live"}
run={"id":rid,"repository":{"id":m.SOURCE_ID},"head_repository":{"id":m.SOURCE_ID},"status":"completed","conclusion":"success","event":"workflow_dispatch","head_branch":"main","path":m.WORKFLOW,"actor":{"id":m.OWNER_ID},"triggering_actor":{"id":m.OWNER_ID},"run_attempt":1,"head_sha":sha}
class Cases(unittest.TestCase):
 def test_valid_repo_run(self):
  self.assertEqual(m.validate_repository(repo),repo["full_name"]);m.validate_run(run,rid)
 def test_wrong_repository(self):
  for change in ({"private":False},{"id":7},{"owner":{"id":8,"login":m.OWNER}}):
   with self.assertRaises(ValueError):m.validate_repository(dict(repo,**change))
 def test_wrong_run(self):
  for change in ({"head_branch":"dev"},{"conclusion":"failure"},{"path":"other.yml"},{"actor":{"id":888}}):
   with self.assertRaises(ValueError):m.validate_run(dict(run,**change),rid)
 def make_fixture(self,extra=False,meta_change=None):
  t=tempfile.TemporaryDirectory();d=pathlib.Path(t.name);z=d/"a.zip";apk=b"synthetic unsigned APK"
  meta=dict(schemaVersion=1,purpose="private-vault-unsigned-release",sourceRepositoryId=m.SOURCE_ID,sourceCommit=sha,sourceRunId=str(rid),sourceRunAttempt=1,applicationId=m.APP,versionCode=9,versionName="2.2.0",sha256=hashlib.sha256(apk).hexdigest(),sizeBytes=len(apk),releaseNotes="Synthetic test")
  meta.update(meta_change or {})
  with zipfile.ZipFile(z,"w") as f:
   f.writestr(m.APK,apk);f.writestr(m.IDENTITY,json.dumps(meta))
   if extra:f.writestr("../escape","invalid")
  data=dict(name=m.ARTIFACT,expired=False,id=53,size_in_bytes=z.stat().st_size,digest="sha256:"+hashlib.sha256(z.read_bytes()).hexdigest(),workflow_run={"id":rid,"repository_id":m.SOURCE_ID,"head_repository_id":m.SOURCE_ID})
  return t,z,data,d/"out"
 def test_artifact_and_extraction(self):
  t,z,a,out=self.make_fixture()
  with t:
   self.assertEqual(m.validate_artifact({"total_count":1,"artifacts":[a]},rid),a);m.unpack(z,out,a,run);self.assertTrue((out/m.APK).exists())
 def test_digest_mismatch(self):
  t,z,a,out=self.make_fixture()
  with t:
   with self.assertRaises(ValueError): m.unpack(z,out,dict(a,digest="sha256:"+"0"*64),run)
 def test_path_traversal(self):
  t,z,a,out=self.make_fixture(extra=True)
  with t:
   with self.assertRaises(ValueError):m.unpack(z,out,a,run)
 def test_provenance_mismatch(self):
  t,z,a,out=self.make_fixture(meta_change={"sourceCommit":"b"*40})
  with t:
   with self.assertRaises(ValueError):m.unpack(z,out,a,run)
if __name__=="__main__":unittest.main()
