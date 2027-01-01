package com.pdfedit.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** installer/SignRelease.java, run as the release does: what it signs is what the app accepts. */
class SignReleaseToolTest {

    private static final String NAME = "WINTECH_PDF_Setup_0.099.exe";

    @TempDir
    Path folder;

    private record Run(int exit, String output) {
    }

    private static KeyPair newKeys() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    private static String base64(byte[] bytes) {
        return Base64.getEncoder().encodeToString(bytes);
    }

    private Path settings(String publicKey) throws IOException {
        return Files.writeString(folder.resolve("application.yml"),
                "app:\n  version: \"0.099\"\n  update:\n    public-key: \"" + publicKey + "\"\n");
    }

    private Path installer() throws IOException {
        return Files.writeString(folder.resolve(NAME), "pretend this is a Setup.exe");
    }

    private static Run run(String privateKey, Object... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8", "../installer/SignRelease.java"));
        Arrays.stream(args).map(Object::toString).forEach(command::add);
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().remove("UPDATE_SIGNING_KEY");
        if (privateKey != null) {
            builder.environment().put("UPDATE_SIGNING_KEY", privateKey);
        }
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Run(process.waitFor(), output);
    }

    @Test
    void whatItSignsTheAppAccepts() throws Exception {
        KeyPair keys = newKeys();
        String publicKey = base64(keys.getPublic().getEncoded());
        Path installer = installer();

        Run run = run(base64(keys.getPrivate().getEncoded()), settings(publicKey), installer);

        assertThat(run.exit()).as(run.output()).isZero();
        String signature = Files.readString(folder.resolve(NAME + ".sig"));
        assertThat(UpdateService.signed(publicKey, signature, UpdateService.sha256(installer), NAME)).isTrue();
        assertThat(run.output()).doesNotContain(base64(keys.getPrivate().getEncoded()));
    }

    @Test
    void aReleaseIsStoppedWithoutThePrivateKey() throws Exception {
        Run run = run(null, settings(base64(newKeys().getPublic().getEncoded())), installer());

        assertThat(run.exit()).isNotZero();
        assertThat(run.output()).contains("UPDATE_SIGNING_KEY").doesNotContain("Exception");
        assertThat(folder.resolve(NAME + ".sig")).doesNotExist();
    }

    @Test
    void aReleaseIsStoppedWhenTheKeysDoNotBelongTogether() throws Exception {
        String other = base64(newKeys().getPrivate().getEncoded());

        Run run = run(other, settings(base64(newKeys().getPublic().getEncoded())), installer());

        assertThat(run.exit()).isNotZero();
        assertThat(run.output()).contains("짝이 맞지 않습니다").doesNotContain(other);
        assertThat(folder.resolve(NAME + ".sig")).doesNotExist();
    }

    @Test
    void aBrokenPrivateKeyIsSaidWithoutShowingIt() throws Exception {
        Run run = run("not-a-key!", settings(base64(newKeys().getPublic().getEncoded())), installer());

        assertThat(run.exit()).isNotZero();
        assertThat(run.output()).contains("UPDATE_SIGNING_KEY").doesNotContain("not-a-key").doesNotContain("Exception");
    }

    @Test
    void withoutAnInstallerItOnlyChecksTheKeys() throws Exception {
        KeyPair keys = newKeys();

        Run run = run(base64(keys.getPrivate().getEncoded()), settings(base64(keys.getPublic().getEncoded())));

        assertThat(run.exit()).as(run.output()).isZero();
    }

    @Test
    void nothingIsSignedWhileTheAppHasNoPublicKey() throws Exception {
        Files.writeString(folder.resolve(NAME + ".sig"), "left from before");

        Run run = run(null, settings(""), installer());

        assertThat(run.exit()).as(run.output()).isZero();
        assertThat(folder.resolve(NAME + ".sig")).doesNotExist();
    }

    /** A key pasted wrong would make every installed copy refuse every update: another key's signature must be told wrong. */
    @Test
    void theKeyInTheAppsSettingsIsReadable() throws Exception {
        Run run = run(base64(newKeys().getPrivate().getEncoded()), "src/main/resources/application.yml");

        assertThat(run.exit()).isNotZero();
        assertThat(run.output()).contains("짝이 맞지 않습니다");
    }
}
