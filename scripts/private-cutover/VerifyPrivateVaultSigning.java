import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;

class VerifyPrivateVaultSigning {
    private static final String EXPECTED = "3beeff138b716168b2f166983d42496b9d24f629b75ee25bdafd16676f06a770";
    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) throw new IllegalStateException();
        return value;
    }
    public static void main(String[] args) {
        byte[] bytes = null;
        char[] storePassword = null, keyPassword = null;
        byte[] signed = null;
        try {
            bytes = Base64.getDecoder().decode(required("RELEASE_KEYSTORE_BASE64").replaceAll("\\s+", ""));
            storePassword = required("RELEASE_STORE_PASSWORD").toCharArray();
            keyPassword = required("RELEASE_KEY_PASSWORD").toCharArray();
            String alias = required("RELEASE_KEY_ALIAS");
            KeyStore store = KeyStore.getInstance("JKS");
            try (var stream = new ByteArrayInputStream(bytes)) {
                store.load(stream, storePassword);
            }
            Certificate certificate = store.getCertificate(alias);
            if (certificate == null || !store.isKeyEntry(alias)) throw new IllegalStateException();
            String certDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded()));
            if (!MessageDigest.isEqual(certDigest.getBytes(StandardCharsets.US_ASCII), EXPECTED.getBytes(StandardCharsets.US_ASCII))) throw new IllegalStateException();
            Key key = store.getKey(alias, keyPassword);
            if (!(key instanceof PrivateKey privateKey) || !"RSA".equalsIgnoreCase(key.getAlgorithm())) throw new IllegalStateException();
            byte[] challenge = new byte[48];
            new java.security.SecureRandom().nextBytes(challenge);
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(privateKey);
            signature.update(challenge);
            signed = signature.sign();
            signature.initVerify(certificate.getPublicKey());
            signature.update(challenge);
            if (!signature.verify(signed)) throw new IllegalStateException();
            System.out.println("Original Android signing identity and private-key access verified.");
        } catch (Throwable ignored) {
            // Never print exception text, key data, passwords, or signature bytes.
            System.err.println("Signing identity verification failed; stopping without publication.");
            System.exit(1);
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
            if (storePassword != null) Arrays.fill(storePassword, (char) 0);
            if (keyPassword != null) Arrays.fill(keyPassword, (char) 0);
            if (signed != null) Arrays.fill(signed, (byte) 0);
        }
    }
}
