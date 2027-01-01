import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Signs the installer, so that installed copies of the app can tell that an update is ours:
 *
 *   java installer/SignRelease.java backend/src/main/resources/application.yml                  (only checks the keys)
 *   java installer/SignRelease.java backend/src/main/resources/application.yml &lt;Setup.exe&gt;    (writes &lt;Setup.exe&gt;.sig)
 *
 * The private key comes from the environment variable UPDATE_SIGNING_KEY (a GitHub secret of that name) and is never
 * printed; the public key is app.update.public-key in application.yml. Both are made with make-signing-key.html.
 * Signed is the line "hash  file name" of the .sha256 file; UpdateService.signed checks the same. While the app has
 * no public key nothing is signed, and the release goes out as before.
 */
public class SignRelease {

    /** Something to put right before releasing, said in Korean. */
    private static class Stop extends RuntimeException {
        Stop(String message) {
            super(message);
        }
    }

    public static void main(String[] args) throws IOException {
        try {
            run(args);
        } catch (Stop e) {
            System.err.println(e.getMessage());
            System.exit(1);
        }
    }

    private static void run(String[] args) throws IOException {
        Path installer = args.length > 1 ? Path.of(args[1]) : null;
        Path signatureFile = installer == null ? null : Path.of(installer + ".sig");
        if (signatureFile != null) {
            Files.deleteIfExists(signatureFile); // one left from an earlier build
        }
        Matcher setting = Pattern.compile("(?m)^\\s*public-key:\\s*\"?([A-Za-z0-9+/=]+)").matcher(Files.readString(Path.of(args[0])));
        if (!setting.find()) {
            System.out.println("app.update.public-key가 비어 있어 서명하지 않습니다.");
            return;
        }
        String secret = System.getenv("UPDATE_SIGNING_KEY");
        if (secret == null || secret.isBlank()) {
            throw new Stop("서명 열쇠가 없습니다. GitHub 비밀 값 UPDATE_SIGNING_KEY를 등록하세요 (설치된 앱은 서명 없는 업데이트를 설치하지 않습니다).");
        }
        PublicKey publicKey;
        try {
            publicKey = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(setting.group(1))));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new Stop("application.yml의 app.update.public-key를 읽을 수 없습니다.");
        }
        PrivateKey privateKey;
        try {
            privateKey = KeyFactory.getInstance("EC")
                    .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(secret.strip())));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new Stop("UPDATE_SIGNING_KEY를 읽을 수 없습니다. 비밀 열쇠 한 줄을 그대로 등록했는지 확인하세요.");
        }
        try {
            sign(privateKey, publicKey, "check");
            if (installer == null) {
                System.out.println("서명 열쇠를 확인했습니다.");
                return;
            }
            String line = sha256(installer) + "  " + installer.getFileName() + "\n";
            Files.writeString(signatureFile, Base64.getEncoder().encodeToString(sign(privateKey, publicKey, line)) + "\n");
            System.out.println("서명했습니다: " + signatureFile.getFileName());
        } catch (GeneralSecurityException e) {
            throw new Stop("서명하지 못했습니다 (" + e.getClass().getSimpleName() + ").");
        }
    }

    /** The signature, after checking it with the public key the app will use. */
    private static byte[] sign(PrivateKey privateKey, PublicKey publicKey, String text) throws GeneralSecurityException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(privateKey);
        signer.update(bytes);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(publicKey);
        verifier.update(bytes);
        if (!verifier.verify(signature)) {
            throw new Stop("UPDATE_SIGNING_KEY와 app.update.public-key의 짝이 맞지 않습니다.");
        }
        return signature;
    }

    private static String sha256(Path file) throws IOException, GeneralSecurityException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            for (int read; (read = in.read(buffer)) > 0; ) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }
}
