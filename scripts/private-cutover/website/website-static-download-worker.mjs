// Static chunks are public bytes of the existing signed APK. No key or privileged token.
// A fixed hash URL serves those exact bytes only; release-policy UI selects the active
// approved stable digest from Supabase. No external network fetch during delivery.
const FIXED=/^\/downloads\/([a-f0-9]{64})\/private-vault\.apk$/;
const APK="application/vnd.android.package-archive";
const unavailable=()=>new Response("Download temporarily unavailable.",{status:503,headers:{"cache-control":"no-store","content-type":"text/plain; charset=utf-8","x-content-type-options":"nosniff"}});
const valid=(manifest,hash)=>manifest&&typeof manifest==="object"&&Object.hasOwn(manifest,hash)&&Number.isSafeInteger(manifest[hash].size)&&manifest[hash].size>0&&manifest[hash].size<=25*1024*1024&&Array.isArray(manifest[hash].parts)&&manifest[hash].parts.length>0&&manifest[hash].parts.length<=32&&manifest[hash].parts.every(n=>Number.isSafeInteger(n)&&n>0&&n<=2*1024*1024)&&manifest[hash].parts.reduce((a,b)=>a+b,0)===manifest[hash].size;
async function handleDownloadResponse(request,env,manifest){
 const url=new URL(request.url);
 const match=FIXED.exec(url.pathname);
 if(!match||!valid(manifest,match[1]))return env.ASSETS.fetch(request);
 if(request.method!=="GET"&&request.method!=="HEAD")return new Response("Method not allowed",{status:405,headers:{"allow":"GET, HEAD","cache-control":"no-store"}});
 const hash=match[1],item=manifest[hash];
 try{
  const bytes=request.method==="GET"?new Uint8Array(item.size):null;
  let pos=0;
  for(let i=0;i<item.parts.length;i++){
   const partUrl=new URL("/downloads/parts/"+hash+"/part-"+i+".bin",url.origin);
   const r=await env.ASSETS.fetch(new Request(partUrl.href,{method:request.method}));
   if(r.status!==200||(r.headers.get("content-length")!==null&&Number(r.headers.get("content-length"))!==item.parts[i])||!/^application\/octet-stream(?:;|$)/i.test(r.headers.get("content-type")||""))return unavailable();
   if(bytes){
    const reader=r.body?.getReader();if(!reader)return unavailable();
    let read=0;
    try{for(;;){const {value,done}=await reader.read();if(done)break;read+=value.length;if(read>item.parts[i])return unavailable();bytes.set(value,pos);pos+=value.length;}}finally{await reader.cancel().catch(()=>{});}
    if(read!==item.parts[i])return unavailable();
   }
  }
  if(bytes){
   if(pos!==item.size)return unavailable();
   const digest=Array.from(new Uint8Array(await crypto.subtle.digest("SHA-256",bytes)),v=>v.toString(16).padStart(2,"0")).join("");
   if(digest!==hash)return unavailable();
  }
  return new Response(bytes,{status:200,headers:{"content-type":APK,"content-length":String(item.size),"content-disposition":'attachment; filename="private-vault.apk"',"x-pv-apk-sha256":hash,"x-pv-apk-size":String(item.size),"cache-control":"public, max-age=86400, immutable","x-content-type-options":"nosniff"}});
 }catch{return unavailable();}
}

export async function handleDownload(request,env,manifest){
 const response=await handleDownloadResponse(request,env,manifest);
 const headers=new Headers(response.headers);
 headers.set("strict-transport-security","max-age=31536000");
 return new Response(response.body,{status:response.status,statusText:response.statusText,headers});
}
