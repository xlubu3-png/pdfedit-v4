package com.pdfedit.service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Service;

import com.pdfedit.dto.UpdateInfo;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Finds out whether a newer version of the app has been published as a GitHub release, and installs it:
 * downloads the release's Setup.exe, checks it against the published SHA-256, starts it and quits, so the
 * installer can replace the files. Only the Windows installer build does this ({@code app.update.enabled}).
 *
 * <p>The release is the only source trusted: the download address must lie under the repository's own
 * release downloads, the file must match the hash the release publishes, and the browser never says what to
 * download - it only asks for "the update that was found".
 *
 * <p>With a public key built in ({@code app.update.public-key}) the installer must also be signed with its private
 * key, which is not in the release: whoever can replace the release's files can replace the hash, not the signature.
 */
@Service
public class UpdateService {

    private static final Logger log = LoggerFactory.getLogger(UpdateService.class);
    private static final Duration CACHE_FOR = Duration.ofHours(6);
    private static final Duration API_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration DOWNLOAD_TIMEOUT = Duration.ofMinutes(10);
    private static final long MAX_INSTALLER_BYTES = 400L * 1024 * 1024;
    /**
     * Letters, digits, dots, dashes and underscores only: the name becomes a file path and is handed to
     * {@code cmd /c start}, where a slash, {@code &} or quote would name another file or run another command.
     */
    private static final Pattern INSTALLER_NAME = Pattern.compile("(?i)^WINTECH_PDF_Setup_[A-Za-z0-9._-]*\\.exe$");
    private static final Pattern SHA256 = Pattern.compile("(?i)\\b([0-9a-f]{64})\\b");

    /** What is needed to install a release: where it is, what it must hash to, where its signature is (or null). */
    record Candidate(String tag, String version, String releaseUrl, String notes, String fileName, String url,
                     String sha256, String signatureUrl) {
    }

    /** Starts the downloaded installer. */
    interface InstallerLauncher {
        void launch(Path installer) throws IOException;
    }

    /** Left in the download folder while an update runs: the version before it, and the one being installed. */
    static final String PENDING = "pending-update.txt";

    private final boolean enabled;
    private final String currentVersion;
    private final String apiBase;
    private final String downloadPrefix;
    /** Base64 of the key the installers are signed with; empty = updates are checked by their hash only. */
    private final String publicKey;
    private final String repo;
    private final HttpClient http;
    private final InstallerLauncher launcher;
    private final Runnable quit;
    private final Path downloadDir;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final AtomicBoolean installing = new AtomicBoolean();

    /** How the update started by the run before this one went; null when it did not start one. */
    private final UpdateInfo.Outcome outcome;
    private volatile Candidate latest;
    private volatile Instant checkedAt;
    private volatile String lastError;

    @Autowired
    public UpdateService(@Value("${app.update.enabled:false}") boolean enabled,
            @Value("${app.version}") String currentVersion,
            @Value("${app.update.repo:xlubu3-png/pdfedit-v4}") String repo,
            @Value("${app.update.api-base:https://api.github.com}") String apiBase,
            @Value("${app.update.download-prefix:}") String downloadPrefix,
            @Value("${app.update.public-key:}") String publicKey,
            ConfigurableApplicationContext context) {
        this(enabled, currentVersion, repo, apiBase, downloadPrefix, publicKey, UpdateService::startAndReopen,
                () -> quitApp(context), Path.of(System.getProperty("java.io.tmpdir"), "WINTECH_PDF_update"));
    }

    UpdateService(boolean enabled, String currentVersion, String repo, String apiBase, String downloadPrefix,
            String publicKey, InstallerLauncher launcher, Runnable quit, Path downloadDir) {
        this.enabled = enabled;
        this.currentVersion = currentVersion;
        this.repo = repo;
        this.apiBase = apiBase.endsWith("/") ? apiBase.substring(0, apiBase.length() - 1) : apiBase;
        this.downloadPrefix = downloadPrefix == null || downloadPrefix.isBlank()
                ? "https://github.com/" + repo + "/releases/download/" : downloadPrefix;
        this.publicKey = publicKey == null ? "" : publicKey.strip();
        this.http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(5)).build();
        this.launcher = launcher;
        this.quit = quit;
        this.downloadDir = downloadDir;
        this.outcome = enabled ? readOutcome() : null;
    }

    /**
     * The note the run that started an installer left ({@link #PENDING}: the version it was and the one it went to),
     * read once and removed: whether this run is now that version.
     */
    private UpdateInfo.Outcome readOutcome() {
        Path pending = downloadDir.resolve(PENDING);
        try {
            if (!Files.exists(pending)) {
                return null;
            }
            List<String> lines = Files.readAllLines(pending);
            Files.deleteIfExists(pending);
            if (lines.size() < 2) {
                return null;
            }
            String to = lines.get(1).strip();
            boolean installed = compareVersions(currentVersion, to) >= 0;
            if (installed) {
                log.info("Updated from {} to {}", lines.get(0).strip(), currentVersion);
            } else {
                log.warn("The update to {} did not happen: still {} (the installer was cancelled or failed)", to,
                        currentVersion);
            }
            return new UpdateInfo.Outcome(lines.get(0).strip(), to, installed);
        } catch (IOException e) {
            return null;
        }
    }

    /** Whether a newer version exists; the answer is remembered for a few hours unless {@code refresh}. */
    public UpdateInfo check(boolean refresh) {
        if (!enabled) {
            return UpdateInfo.disabled(currentVersion);
        }
        Instant at = checkedAt;
        if (refresh || at == null || Duration.between(at, Instant.now()).compareTo(CACHE_FOR) > 0) {
            fetchLatest();
        }
        Candidate found = latest;
        boolean newer = found != null && compareVersions(found.version(), currentVersion) > 0;
        return new UpdateInfo(true, currentVersion, found == null ? null : found.version(), newer,
                found == null ? null : found.releaseUrl(), found == null ? null : found.notes(), lastError, outcome);
    }

    /**
     * Downloads the newest release's installer, checks it, starts it and then quits the app.
     *
     * @throws UpdateFailedException when there is nothing newer, the download fails, or the file does not
     *                               match its published hash
     */
    public void install() {
        if (!enabled) {
            throw new UpdateFailedException("이 실행 방식에서는 자동 업데이트를 쓸 수 없습니다.");
        }
        if (!installing.compareAndSet(false, true)) {
            throw new UpdateFailedException("이미 업데이트를 진행하고 있습니다.");
        }
        try {
            if (latest == null) {
                fetchLatest();
            }
            Candidate found = latest;
            if (found == null || compareVersions(found.version(), currentVersion) <= 0) {
                throw new UpdateFailedException("설치할 새 버전이 없습니다.");
            }
            Path file = download(found);
            Path pending = downloadDir.resolve(PENDING);
            try {
                // For the next start to tell whether the update happened.
                Files.writeString(pending, currentVersion + "\n" + found.version() + "\n");
                launcher.launch(file);
            } catch (IOException e) {
                try {
                    Files.deleteIfExists(pending);
                } catch (IOException ignored) {
                    // the next start then says the update did not happen, which is true
                }
                log.warn("Could not start the installer {}: {}", file, e.toString());
                throw new UpdateFailedException("설치 프로그램을 실행하지 못했습니다. " + reason(e), e);
            }
            log.info("Started the installer of {}; quitting so it can replace the files", found.version());
            Thread.ofVirtual().start(() -> {
                try {
                    Thread.sleep(2000); // lets the answer to the browser go out first
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                quit.run();
            });
        } finally {
            installing.set(false);
        }
    }

    private void fetchLatest() {
        checkedAt = Instant.now();
        try {
            String url = apiBase + "/repos/" + repo + "/releases/latest";
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(API_TIMEOUT)
                            .header("Accept", "application/vnd.github+json")
                            .header("User-Agent", "WINTECH_PDF/" + currentVersion).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                latest = null;
                lastError = null; // nothing published yet is not an error
                return;
            }
            if (response.statusCode() != 200) {
                throw new IOException("GitHub가 " + response.statusCode() + " 오류로 응답했습니다.");
            }
            latest = parse(response.body());
            lastError = latest == null ? "릴리스에 설치 파일(WINTECH_PDF_Setup_*.exe)이 없습니다." : null;
        } catch (IOException | RuntimeException e) {
            lastError = "업데이트 정보를 가져오지 못했습니다. " + reason(e);
            log.info("Update check failed: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lastError = "업데이트 확인이 중단되었습니다.";
        }
    }

    /** The installable release in a GitHub "latest release" answer, or null when it carries no installer. */
    Candidate parse(String json) {
        JsonNode release = mapper.readTree(json);
        String tag = release.path("tag_name").asString("");
        JsonNode assets = release.path("assets");
        JsonNode installer = null;
        for (JsonNode asset : assets) {
            if (INSTALLER_NAME.matcher(asset.path("name").asString("")).matches()) {
                installer = asset;
                break;
            }
        }
        if (tag.isBlank() || installer == null) {
            return null;
        }
        String name = installer.path("name").asString("");
        String url = installer.path("browser_download_url").asString("");
        String sha = hashOf(installer.path("digest").asString(""));
        if (sha == null) {
            // Otherwise the release carries "<installer>.sha256" next to the installer.
            for (JsonNode asset : assets) {
                if (asset.path("name").asString("").equalsIgnoreCase(name + ".sha256")) {
                    sha = fetchHash(asset.path("browser_download_url").asString(""));
                    break;
                }
            }
        }
        String signatureUrl = null;
        for (JsonNode asset : assets) {
            if (asset.path("name").asString("").equalsIgnoreCase(name + ".sig")) {
                signatureUrl = asset.path("browser_download_url").asString("");
                break;
            }
        }
        return new Candidate(tag, tag.replaceFirst("^[vV]", ""), release.path("html_url").asString(""),
                release.path("body").asString(""), name, url, sha, signatureUrl);
    }

    private String fetchHash(String url) {
        if (!allowed(url)) {
            return null;
        }
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(API_TIMEOUT)
                            .header("User-Agent", "WINTECH_PDF/" + currentVersion).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? hashOf(response.body()) : null;
        } catch (IOException | RuntimeException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Why talking to GitHub (or starting the installer) failed, said in Korean for the screen. The exception's own
     * text is English ("Connection refused", "HTTP/1.1 header parser received no bytes") and goes to the log only;
     * a message of this class's own, already in Korean, is kept.
     */
    static String reason(Exception e) {
        if (e instanceof HttpTimeoutException) {
            return "GitHub가 응답하지 않습니다. 잠시 후 다시 시도해 주세요.";
        }
        if (e instanceof ConnectException || e instanceof UnknownHostException) {
            return "인터넷 연결을 확인해 주세요.";
        }
        String message = e.getMessage();
        if (message != null && message.chars().anyMatch(c -> c >= '가' && c <= '힣')) {
            return message;
        }
        return "잠시 후 다시 시도해 주세요.";
    }

    /** A SHA-256 (64 hex digits) found in {@code text} such as "sha256:ab12..." or "ab12...  file.exe", or null. */
    static String hashOf(String text) {
        Matcher m = SHA256.matcher(text == null ? "" : text);
        return m.find() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    private boolean allowed(String url) {
        return url != null && url.startsWith(downloadPrefix);
    }

    private Path download(Candidate found) {
        if (!allowed(found.url())) {
            throw new UpdateFailedException("릴리스의 다운로드 주소가 이 프로그램의 저장소가 아닙니다. 설치하지 않았습니다.");
        }
        if (found.sha256() == null) {
            throw new UpdateFailedException("릴리스에 검증용 해시(SHA-256)가 없어 설치하지 않았습니다.");
        }
        try {
            // Before the installer: what cannot be installed is not worth a download of over 100 MB.
            String signature = publicKey.isEmpty() ? null : fetchSignature(found);
            Files.createDirectories(downloadDir);
            Path target = downloadDir.resolve(found.fileName());
            Path partial = downloadDir.resolve(found.fileName() + ".part");
            Files.deleteIfExists(partial);
            HttpResponse<Path> response = http.send(
                    HttpRequest.newBuilder(URI.create(found.url())).timeout(DOWNLOAD_TIMEOUT)
                            .header("User-Agent", "WINTECH_PDF/" + currentVersion).GET().build(),
                    HttpResponse.BodyHandlers.ofFile(partial));
            if (response.statusCode() != 200) {
                Files.deleteIfExists(partial);
                throw new UpdateFailedException("설치 파일을 내려받지 못했습니다 (HTTP " + response.statusCode() + ").");
            }
            if (Files.size(partial) > MAX_INSTALLER_BYTES) {
                Files.deleteIfExists(partial);
                throw new UpdateFailedException("설치 파일이 비정상적으로 큽니다. 설치하지 않았습니다.");
            }
            String actual = sha256(partial);
            if (!actual.equalsIgnoreCase(found.sha256())) {
                Files.deleteIfExists(partial);
                throw new UpdateFailedException("내려받은 파일이 릴리스의 검증값과 다릅니다. 설치하지 않았습니다.");
            }
            if (signature != null && !signed(publicKey, signature, actual, found.fileName())) {
                Files.deleteIfExists(partial);
                log.warn("The installer {} is not signed with this app's key", found.url());
                throw new UpdateFailedException("설치 파일의 서명이 맞지 않습니다. 설치하지 않았습니다.");
            }
            Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException e) {
            log.warn("Could not download the installer {}: {}", found.url(), e.toString());
            throw new UpdateFailedException("설치 파일을 내려받지 못했습니다. " + reason(e), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UpdateFailedException("업데이트가 중단되었습니다.", e);
        }
    }

    /**
     * The text of the release's signature file. The signature covers the installer's name, so a name of another
     * version than the release's is refused here: an old signed installer cannot be passed off as a new version.
     */
    private String fetchSignature(Candidate found) throws IOException, InterruptedException {
        if (found.signatureUrl() == null || !allowed(found.signatureUrl())) {
            throw new UpdateFailedException("릴리스에 서명이 없어 설치하지 않았습니다.");
        }
        if (!found.fileName().equalsIgnoreCase("WINTECH_PDF_Setup_" + found.version() + ".exe")) {
            throw new UpdateFailedException("설치 파일과 릴리스의 버전이 다릅니다. 설치하지 않았습니다.");
        }
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(found.signatureUrl())).timeout(API_TIMEOUT)
                        .header("User-Agent", "WINTECH_PDF/" + currentVersion).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new UpdateFailedException("설치 파일의 서명을 내려받지 못했습니다 (HTTP " + response.statusCode() + ").");
        }
        return response.body();
    }

    /**
     * Whether {@code signature} (Base64, ECDSA P-256 with SHA-256) was made with the private key of {@code publicKey}
     * over the line {@code installer/SignRelease.java} signs: "hash  file name", as in the .sha256 file.
     */
    static boolean signed(String publicKey, String signature, String sha256, String fileName) {
        try {
            PublicKey key = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKey)));
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(key);
            verifier.update((sha256 + "  " + fileName + "\n").getBytes(StandardCharsets.UTF_8));
            return verifier.verify(Base64.getDecoder().decode(signature.strip()));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            log.warn("Could not check the installer's signature: {}", e.toString());
            return false;
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file)) {
                byte[] buffer = new byte[1 << 16];
                for (int read; (read = in.read(buffer)) > 0; ) {
                    digest.update(buffer, 0, read);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Compares dotted numeric versions ("0.051" &lt; "0.100" &lt; "1.0"): positive when {@code a} is newer.
     * Anything that is not a number counts as zero.
     */
    public static int compareVersions(String a, String b) {
        String[] x = a.replaceFirst("^[vV]", "").split("\\.");
        String[] y = b.replaceFirst("^[vV]", "").split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            long left = i < x.length ? number(x[i]) : 0;
            long right = i < y.length ? number(y[i]) : 0;
            if (left != right) {
                return Long.compare(left, right);
            }
        }
        return 0;
    }

    private static long number(String part) {
        try {
            return Long.parseLong(part.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Opens the installer the way double-clicking it would (which brings up Windows' permission prompt) and, once it
     * is done - installed, cancelled or failed - starts the program again, so the user does not have to: the new
     * version, or the old one still there. A small hidden PowerShell does the waiting, as this app quits meanwhile.
     */
    private static void startAndReopen(Path installer) throws IOException {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            throw new IOException("Windows에서만 설치할 수 있습니다.");
        }
        String app = ProcessHandle.current().info().command().orElse("");
        if (!app.toLowerCase(Locale.ROOT).endsWith(".exe") || app.toLowerCase(Locale.ROOT).endsWith("java.exe")
                || app.toLowerCase(Locale.ROOT).endsWith("javaw.exe")) {
            // Not the installed program's own launcher: just the installer, as before.
            new ProcessBuilder("cmd.exe", "/c", "start", "", installer.toString()).start();
            return;
        }
        new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                "-Command", reopenScript(installer.toString(), app)).start();
    }

    /** The PowerShell that runs the installer, waits for it, then starts the program (paths quoted for it). */
    static String reopenScript(String installer, String app) {
        return "try { Start-Process -FilePath " + quote(installer) + " -Wait } catch { }; "
                + "Start-Sleep -Seconds 2; Start-Process -FilePath " + quote(app);
    }

    private static String quote(String path) {
        return "'" + path.replace("'", "''") + "'";
    }

    private static void quitApp(ConfigurableApplicationContext context) {
        System.exit(SpringApplication.exit(context));
    }
}
