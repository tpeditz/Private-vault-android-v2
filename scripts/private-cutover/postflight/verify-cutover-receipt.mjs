import {createPrivateKey,createPublicKey,verify,createHash} from "node:crypto";
import {readFileSync} from "node:fs";
try{
 const oldBytes=readFileSync("scripts/private-cutover/original-receipt.json");
 if(createHash("sha256").update(oldBytes).digest("hex")!=="9c468f1bdec8347ca68008d0da9d993d1fa5319148c0e5518d4b5e68362b5d36")throw Error();
 const original=JSON.parse(oldBytes), receipt=JSON.parse(readFileSync(process.argv[2]));
 const encoded=process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;delete process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
 if(!encoded)throw Error();
 const der=Buffer.from(encoded,"base64");let key;
 try{key=createPrivateKey({key:der,format:"der",type:"pkcs8"});}finally{der.fill(0);}
 if(key.asymmetricKeyType!=="ed25519")throw Error();
 const pub=createPublicKey(key);
 for(const obj of [original,receipt])if(!verify(null,Buffer.from(obj.payload),pub,Buffer.from(obj.signature,"base64")))throw Error();
 console.log("Original and new public OTA receipts both verify against the unchanged signing identity.");
}catch{process.exitCode=1;console.error("OTA receipt signature verification failed.");}
