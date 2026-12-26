// Runs in the protected publication job, never the APK parser job.
import { createHash, createPrivateKey, createPublicKey, sign, verify } from "node:crypto";
import { createReadStream, statSync, readFileSync, writeFileSync } from "node:fs";

const [manifestPath, apkPath, verifiedPath, releasePath, outputPath] = process.argv.slice(2);
const repo = "tpeditz/Private-vault-android-v2";
const app = "com.tpeditz.privatevault.v2";
const cert = "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770";
const fail = () => { throw new Error("Release receipt preconditions failed."); };
function json(path, max) {
  if (statSync(path).size > max) fail();
  return JSON.parse(readFileSync(path, "utf8"));
}
const manifest = json(manifestPath, 262144);
if (typeof manifest.signingCertSha256 !== "string" ||
    !/^(?:[0-9a-f]{64}|(?:[0-9a-f]{2}:){31}[0-9a-f]{2})$/i.test(manifest.signingCertSha256)) fail();
manifest.signingCertSha256 = manifest.signingCertSha256.replaceAll(":", "").toLowerCase();
const verified = json(verifiedPath, 8192);
const { versionName, versionCode, sha256, sizeBytes, apkUrl } = verified;
const fields = ["applicationId", "versionName", "versionCode", "sha256", "sizeBytes", "signingCertSha256", "apkUrl"];
if (Object.keys(verified).length !== fields.length || fields.some(k => !Object.hasOwn(verified, k) || verified[k] !== manifest[k]) ||
    manifest.schemaVersion !== 1 || verified.applicationId !== app || verified.signingCertSha256 !== cert ||
    typeof versionName !== "string" || !/^[0-9]{1,6}\.[0-9]{1,6}\.[0-9]{1,6}$/.test(versionName) ||
    !Number.isSafeInteger(versionCode) || versionCode < 1 || versionCode > 2147483647 ||
    typeof sha256 !== "string" || !/^[0-9a-f]{64}$/.test(sha256) ||
    !Number.isSafeInteger(sizeBytes) || sizeBytes < 1 || sizeBytes > 262144000 || statSync(apkPath).size !== sizeBytes) fail();
const tag = "v" + versionName;
// The public release tag points to the public workflow commit. The signed
// receipt separately records the validated, owner-dispatched private build.
const sourceCommit = process.env.BUILD_SOURCE_SHA;
const sourceRun = process.env.BUILD_SOURCE_RUN_ID;
if (process.env.GITHUB_REPOSITORY_ID !== "1446021475" ||
    !/^[a-f0-9]{40}$/.test(sourceCommit ?? "") ||
    !/^[1-9][0-9]{0,19}$/.test(sourceRun ?? "") || versionCode <= 8) fail();
if (apkUrl !== `https://github.com/${repo}/releases/download/${tag}/private-vault.apk` ||
    process.env.GITHUB_REPOSITORY !== repo || process.env.GITHUB_REF !== "refs/heads/main" ||
    process.env.TAG_NAME !== tag ||
    !/^[1-9][0-9]{0,19}$/.test(process.env.GITHUB_RUN_ID ?? "") ||
    !/^[a-f0-9]{40}$/.test(process.env.GITHUB_SHA ?? "")) fail();

const hash = createHash("sha256");
for await (const chunk of createReadStream(apkPath)) hash.update(chunk);
if (hash.digest("hex") !== sha256) fail();

const draft = json(releasePath, 1048576);
const releases = draft?.tag_name === tag ? [draft] : [];
if (releases.length !== 1 || releases[0].draft !== true || releases[0].target_commitish !== process.env.GITHUB_SHA || !Array.isArray(releases[0].assets)) fail();
const matches = releases[0].assets.filter(a => a?.name === "private-vault.apk");
if (matches.length !== 1) fail();
const asset = matches[0];
// GitHub uses an untagged-20hex temporary locator for unpublished releases.
// The signed claim always uses the expected canonical, versioned public URL.
// Verify exact canonical URL, asset ID and digest again after promotion.
const draftPrefix = "https://github.com/" + repo + "/releases/download/";
const temporary = typeof asset.browser_download_url === "string" &&
    asset.browser_download_url.startsWith(draftPrefix) &&
    /^untagged-[a-f0-9]{20}\/private-vault\.apk$/.test(asset.browser_download_url.slice(draftPrefix.length));
if (!Number.isSafeInteger(asset.id) || asset.id < 1 || (asset.browser_download_url !== apkUrl && !temporary) ||
    asset.state !== "uploaded" || asset.size !== sizeBytes || asset.digest !== "sha256:" + sha256) fail();

const encoded = process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
delete process.env.PV_RELEASE_RECEIPT_PRIVATE_KEY;
if (!encoded) fail();
const der = Buffer.from(encoded, "base64");
let key;
try {
  key = createPrivateKey({ key: der, format: "der", type: "pkcs8" });
} finally {
  der.fill(0);
}
if (key.asymmetricKeyType !== "ed25519") fail();
const payload = JSON.stringify({
  schemaVersion: 1, purpose: "private-vault-apk-verification", repository: repo,
  applicationId: app, tag, versionName, versionCode, sha256, sizeBytes,
  signingCertSha256: cert, apkUrl, assetId: asset.id, sdkBuildTools: "36.1.0",
  verifiedAt: Math.floor(Date.now() / 1000),
  workflowRunId: sourceRun, commitSha: sourceCommit,
});
const signature = sign(null, Buffer.from(payload), key);
if (!verify(null, Buffer.from(payload), createPublicKey(key), signature)) fail();
writeFileSync(outputPath, JSON.stringify({payload, signature: signature.toString("base64")}), {flag:"wx", mode:0o600});

