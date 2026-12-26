import {createHash,createPrivateKey,createPublicKey,sign,verify} from "node:crypto";
import {readFileSync,writeFileSync} from "node:fs";
const fail=()=>{throw new Error("Receipt cutover precondition failed.");};
const repo=process.env.GITHUB_REPOSITORY;
const canonical="tpeditz/Private-vault-android-v2";
const sha="f46dcbe17796c9aa3ac63fddd66b551da8583bb954bbf51b55b52f1da796d26f";
const cert="3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770";
const apkUrl="https://github.com/"+canonical+"/releases/download/v2.1.2/private-vault.apk";
const expected={applicationId:"com.tpeditz.privatevault.v2",versionName:"2.1.2",versionCode:8,sha256:sha,sizeBytes:4614878,signingCertSha256:cert,apkUrl};
const originalDigest="9c468f1bdec8347ca68008d0da9d993d1fa5319148c0e5518d4b5e68362b5d36";
const manifestDigest="4d10e4a0d74c2a693b895444309052e0a92dda0a9f35f016bf43e6d2d810e6d7";
function read(path,max){const b=readFileSync(path);if(b.length>max)fail();return b;}
const [identityPath,originalPath,assetPath,metaPath,output]=process.argv.slice(2);
if(process.env.GITHUB_REPOSITORY_ID!=="1446021475"||process.env.GITHUB_REF!=="refs/heads/main"||!["tpeditz/Private-vault-updates",canonical].includes(repo))fail();
const id=JSON.parse(read(identityPath,8192));
if(Object.keys(id).length!==Object.keys(expected).length||Object.keys(expected).some(k=>id[k]!==expected[k]))fail();
const originalBytes=read(originalPath,8192);
if(createHash("sha256").update(originalBytes).digest("hex")!==originalDigest)fail();
const original=JSON.parse(originalBytes);const old=JSON.parse(original.payload);
if(old.schemaVersion!==1||old.purpose!=="private-vault-apk-verification"||old.repository!==canonical||old.tag!=="v2.1.2"||old.assetId!==934481028||
old.sdkBuildTools!=="36.1.0"||old.commitSha!=="a351e6702f2e89ef84b6062b6e46022b97b7733f"||old.workflowRunId!=="51586278719"||Object.keys(expected).some(k=>old[k]!==expected[k]))fail();
const r=JSON.parse(read(metaPath,1048576));
if(r.tag_name!=="v2.1.2"||r.draft!==false||r.prerelease!==false||r.assets.length!==3)fail();
const exact={"private-vault.apk":[4614878,sha],"update.json":[704,manifestDigest],"original-apk-verification.json":[823,originalDigest]};
if(new Set(r.assets.map(a=>a.name)).size!==3||r.assets.some(a=>!Object.hasOwn(exact,a.name)||a.state!=="uploaded"||!Number.isSafeInteger(a.id)||a.id<1||a.size!==exact[a.name][0]||a.digest!=="sha256:"+exact[a.name][1]||a.browser_download_url!=="https://github.com/"+repo+"/releases/download/v2.1.2/"+a.name))fail();
const assetId=r.assets.find(a=>a.name==="private-vault.apk").id;
if(assetId===old.assetId||String(assetId)!==read(assetPath,64).toString().trim())fail();
const encoded=process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;delete process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
if(!encoded)fail();
const der=Buffer.from(encoded,"base64");let privateKey;
try {privateKey=createPrivateKey({key:der,format:"der",type:"pkcs8"});} finally {der.fill(0);}
if(privateKey.asymmetricKeyType!=="ed25519"||!verify(null,Buffer.from(original.payload),createPublicKey(privateKey),Buffer.from(original.signature,"base64")))fail();
const payload=JSON.stringify({...old,assetId,verifiedAt:Math.floor(Date.now()/1000)});
const signature=sign(null,Buffer.from(payload),privateKey);
if(!verify(null,Buffer.from(payload),createPublicKey(privateKey),signature))fail();
writeFileSync(output,JSON.stringify({payload,signature:signature.toString("base64")}),{flag:"wx",mode:0o600});
console.log("Signed receipt for exact pre-existing APK and mirror asset ID; canonical future URL unchanged.");
