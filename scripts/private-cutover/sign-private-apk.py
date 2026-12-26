#!/usr/bin/env python3
"""Sign only the verified owner build, inside a restricted network-free container."""
import base64,datetime,hashlib,json,os,pathlib,re,subprocess,sys,tempfile,uuid
from release_draft import APP,CERT,MAX_APK,REPO,guard,require,sha,version
IMAGE="docker.io/library/ubuntu@sha256:2cdbdced2e493da98397988c0b9d4da21e8d4e4294a9bda51ee17d2df95e246a"
def main(src,out):
    guard()
    identity=json.loads((src/"build-identity.json").read_text())
    apk=(src/"private-vault-unsigned.apk").resolve()
    require(identity["applicationId"]==APP and identity["sizeBytes"]==apk.stat().st_size and 0<apk.stat().st_size<=MAX_APK and identity["sha256"]==sha(apk),"Unsigned artifact does not match identity")
    version(identity["versionName"])
    require(type(identity["versionCode"]) is int and 8<identity["versionCode"]<=2147483647,"Invalid release version")
    sdk=pathlib.Path(os.environ["ANDROID_HOME"])/"build-tools"/"36.1.0"
    jdk=pathlib.Path(os.environ["JAVA_HOME"])
    require(sha(sdk/"lib/apksigner.jar")=="71e18adf733f5e112d1f062dbe6b0c2eb439a4d7c773d083c42a703c66f56df1","SDK signer pin mismatch")
    out.mkdir(parents=True,exist_ok=False);out=out.resolve()
    # The original key is verified before it is decoded into the temporary mount.
    subprocess.run(["java","scripts/private-cutover/VerifyPrivateVaultSigning.java"],check=True,timeout=60,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as folder:
        tmp=pathlib.Path(folder);key=tmp/"release.jks"
        key.write_bytes(base64.b64decode(re.sub(r"\s+","",os.environ["RELEASE_KEYSTORE_BASE64"]),validate=True));key.chmod(0o600)
        name="pv-sign-"+uuid.uuid4().hex
        uid=f"{os.getuid()}:{os.getgid()}"
        base=["/usr/bin/docker","run","--pull=never","--platform","linux/amd64","--rm","--name",name,"--network=none","--ipc=none","--read-only","--cap-drop=ALL","--security-opt=no-new-privileges:true","--user",uid,"--pids-limit=128","--memory=1024m","--cpus=2","--log-driver=none","--tmpfs=/tmp:rw,nosuid,nodev,noexec,size=128m","--workdir=/tmp","--env=HOME=/tmp","--mount",f"type=bind,source={sdk.resolve()},target=/sdk,readonly","--mount",f"type=bind,source={jdk.resolve()},target=/jdk,readonly","--mount",f"type=bind,source={apk},target=/input.apk,readonly","--mount",f"type=bind,source={out},target=/out"]
        def invoke(args,secret=False):
            argv=list(base);env={}
            if secret:
                argv.extend(["--mount",f"type=bind,source={key.resolve()},target=/release.jks,readonly","--env=RELEASE_STORE_PASSWORD","--env=RELEASE_KEY_PASSWORD"])
                env={k:os.environ[k] for k in ("RELEASE_STORE_PASSWORD","RELEASE_KEY_PASSWORD")}
            try:
                subprocess.run(argv+[IMAGE]+args,env=env,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,stdin=subprocess.DEVNULL,check=True,timeout=120)
            finally:
                subprocess.run(["/usr/bin/docker","rm","-f",name],env={},stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=15)
        invoke(["/sdk/zipalign","-P","16","-f","4","/input.apk","/out/aligned.apk"])
        invoke(["/jdk/bin/java","-XX:ActiveProcessorCount=2","-Xmx512m","-jar","/sdk/lib/apksigner.jar","sign","--ks","/release.jks","--ks-key-alias",os.environ["RELEASE_KEY_ALIAS"],"--ks-pass","env:RELEASE_STORE_PASSWORD","--key-pass","env:RELEASE_KEY_PASSWORD","--v2-signing-enabled","true","--out","/out/private-vault.apk","/out/aligned.apk"],True)
    (out/"aligned.apk").unlink()
    final=out/"private-vault.apk";require(0<final.stat().st_size<=MAX_APK,"Signed APK too large for website")
    v=identity["versionName"]
    manifest={"schemaVersion":1,"applicationId":APP,"versionCode":identity["versionCode"],"versionName":v,"apkUrl":f"https://github.com/{REPO}/releases/download/v{v}/private-vault.apk","sha256":sha(final),"sizeBytes":final.stat().st_size,"publishedAt":datetime.datetime.now(datetime.timezone.utc).isoformat().replace("+00:00","Z"),"releaseNotes":identity["releaseNotes"],"signingCertSha256":CERT}
    (out/"update.json").write_text(json.dumps(manifest,indent=2))
    print("Private build signed with original Android identity; no public release created.")
if __name__=="__main__":
    try:main(*map(pathlib.Path,sys.argv[1:]))
    except Exception:raise SystemExit("Signing stopped safely; no release was published.")
