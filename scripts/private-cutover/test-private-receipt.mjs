import {generateKeyPairSync,createHash,verify} from "node:crypto";
import {mkdtempSync,writeFileSync,readFileSync,rmSync} from "node:fs";
import {join,dirname} from "node:path";
import {tmpdir} from "node:os";
import {spawnSync} from "node:child_process";
import {fileURLToPath} from "node:url";
import assert from "node:assert/strict";
const root=mkdtempSync(join(tmpdir(),"pv-receipt-test-"));
const script=join(dirname(fileURLToPath(import.meta.url)),"sign-private-receipt.mjs");
try{
 const apk=Buffer.from("synthetic APK fixture");
 const tag="v2.2.0",mirrorCommit="a".repeat(40),sourceCommit="b".repeat(40);
 const repo="tpeditz/Private-vault-android-v2",cert="3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770";
 const ident={applicationId:"com.tpeditz.privatevault.v2",versionName:"2.2.0",versionCode:9,sha256:createHash("sha256").update(apk).digest("hex"),sizeBytes:apk.length,signingCertSha256:cert,apkUrl:"https://github.com/"+repo+"/releases/download/"+tag+"/private-vault.apk"};
 const draft={tag_name:tag,draft:true,target_commitish:mirrorCommit,assets:[{name:"private-vault.apk",id:123,state:"uploaded",size:apk.length,digest:"sha256:"+ident.sha256,browser_download_url:ident.apkUrl}]};
 const paths=["update.json","private-vault.apk","verified.json","draft.json","apk-verification.json"].map(x=>join(root,x));
 writeFileSync(paths[0],JSON.stringify({schemaVersion:1,...ident}));writeFileSync(paths[1],apk);writeFileSync(paths[2],JSON.stringify(ident));writeFileSync(paths[3],JSON.stringify(draft));
 const key=generateKeyPairSync("ed25519");
 const env={...process.env,GITHUB_REPOSITORY:repo,GITHUB_REPOSITORY_ID:"1446021475",GITHUB_REF:"refs/heads/main",TAG_NAME:tag,GITHUB_RUN_ID:"456",GITHUB_SHA:mirrorCommit,BUILD_SOURCE_SHA:sourceCommit,BUILD_SOURCE_RUN_ID:"789",PV_RELEASE_RECEIPT_PRIVATE_KEY:key.privateKey.export({type:"pkcs8",format:"der"}).toString("base64")};
 const first=spawnSync(process.execPath,[script,...paths],{env,encoding:"utf8"});
 assert.equal(first.status,0,first.stderr);
 const receipt=JSON.parse(readFileSync(paths[4],"utf8")),claim=JSON.parse(receipt.payload);
 assert.equal(claim.commitSha,sourceCommit);assert.equal(claim.workflowRunId,"789");assert.equal(claim.assetId,123);
 assert(verify(null,Buffer.from(receipt.payload),key.publicKey,Buffer.from(receipt.signature,"base64")));
 // A mismatched draft target must not generate another receipt.
 writeFileSync(paths[3],JSON.stringify({...draft,target_commitish:sourceCommit}));
 const invalid=spawnSync(process.execPath,[script,...paths.slice(0,4),join(root,"invalid.json")],{env,encoding:"utf8"});
 assert.notEqual(invalid.status,0);
 console.log("Synthetic receipt signature and private-source provenance verified; wrong draft rejected.");
}finally{rmSync(root,{recursive:true,force:true});}
