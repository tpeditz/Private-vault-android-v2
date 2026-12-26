import {createHash, createPrivateKey, createPublicKey, verify} from "node:crypto";
import {readFileSync} from "node:fs";
try {
 const bytes=readFileSync(process.argv[2]);
 if(createHash("sha256").update(bytes).digest("hex")!=="9c468f1bdec8347ca68008d0da9d993d1fa5319148c0e5518d4b5e68362b5d36") throw Error();
 const old=JSON.parse(bytes);
 const secret=process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
 delete process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
 if(!secret) throw Error();
 const der=Buffer.from(secret,"base64");
 let key;
 try {key=createPrivateKey({key:der,format:"der",type:"pkcs8"});} finally {der.fill(0);}
 if(key.asymmetricKeyType!=="ed25519"||!verify(null,Buffer.from(old.payload),createPublicKey(key),Buffer.from(old.signature,"base64"))) throw Error();
 console.log("Existing release receipt validates with this credential.");
} catch {console.error("Receipt key identity check failed.");process.exit(1);}
