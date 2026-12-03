package com.riftforged.aicompanion.update;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tells server admins when a newer AI Companion release is out. Polls the project's GitHub
 * "latest release" endpoint once at startup and then every {@link #CHECK_INTERVAL_HOURS} hours,
 * compares its tag (e.g. "v1.2.0") against the running version, and when it's newer logs one
 * console warning per new version plus hands {@link #adminNotice()} to the platform's join
 * handler so ops see it in chat when they log in.
 *
 * <p>Publishing a future version therefore only takes creating a GitHub Release whose tag is the
 * new version number — drafts and pre-releases are skipped by GitHub's /releases/latest itself.
 * Every failure (offline, rate-limited, no releases yet, unparseable tag) is silent apart from a
 * FINE-level log line: an update check must never get in the way of the mod working.
 *
 * <p>Mirrors common's com.riftforged.aicompanion.update.UpdateChecker — duplicated here
 * since paper/ doesn't depend on the common/ module (see common/pom.xml); keep the two in sync.
 */
public final class UpdateChecker {
    public static final String RELEASES_PAGE = "https://github.com/jeremiah-miclat/aiplugin/releases";
    private static final String LATEST_RELEASE_API =
        "https://api.github.com/repos/jeremiah-miclat/aiplugin/releases/latest";
    private static final long CHECK_INTERVAL_HOURS = 12;

    private final Logger logger;
    private final String currentVersion;
    private final HttpClient httpClient;
    private final ScheduledExecutorService scheduler;

    private volatile String latestVersion;
    private volatile String latestUrl;
    private volatile String lastAnnounced;

    public UpdateChecker(Logger logger, String currentVersion) {
        this.logger = logger;
        this.currentVersion = currentVersion == null ? "" : currentVersion.trim();
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "ai-companion-update-check");
            t.setDaemon(true);
            return t;
        });
    }

    /** Starts the periodic check (first run immediately, off-thread). Call once at server start. */
    public void start() {
        scheduler.scheduleWithFixedDelay(this::checkNow, 0, CHECK_INTERVAL_HOURS, TimeUnit.HOURS);
    }

    public void stop() {
        scheduler.shutdownNow();
    }

    /** The chat line to show an admin on join, or null if this install is up to date (or the
     *  check hasn't succeeded yet). */
    public String adminNotice() {
        String latest = latestVersion;
        if (latest == null) return null;
        return "AI Companion " + latest + " is available (this server runs " + currentVersion
            + "). Download: " + latestUrl;
    }

    void checkNow() {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(LATEST_RELEASE_API))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "AiCompanion-UpdateChecker")
                .GET()
                .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.fine("[ai-companion] update check: HTTP " + response.statusCode());
                return;
            }
            JsonObject release = JsonParser.parseString(response.body()).getAsJsonObject();
            String tag = release.has("tag_name") ? release.get("tag_name").getAsString() : "";
            String url = release.has("html_url") ? release.get("html_url").getAsString() : RELEASES_PAGE;
            String latest = stripPrefix(tag);

            if (compareVersions(latest, currentVersion) > 0) {
                this.latestUrl = url;
                this.latestVersion = latest;
                if (!latest.equals(lastAnnounced)) {
                    lastAnnounced = latest;
                    logger.warning("[ai-companion] A new version is available: " + latest
                        + " (running " + currentVersion + "). Download: " + url);
                }
            } else {
                this.latestVersion = null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            logger.log(Level.FINE, "[ai-companion] update check failed", e);
        }
    }

    private static String stripPrefix(String tag) {
        String t = tag == null ? "" : tag.trim();
        if (t.startsWith("v") || t.startsWith("V")) t = t.substring(1);
        return t;
    }

    /**
     * Compares dotted numeric versions ("1.10.0" > "1.9.2"); anything after a '-' or '+' is
     * ignored. Returns 0 when either side has no leading number, so a malformed tag never
     * triggers a notice.
     */
    static int compareVersions(String a, String b) {
        int[] x = parse(a);
        int[] y = parse(b);
        if (x.length == 0 || y.length == 0) return 0;
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? x[i] : 0;
            int yi = i < y.length ? y[i] : 0;
            if (xi != yi) return Integer.compare(xi, yi);
        }
        return 0;
    }

    private static int[] parse(String version) {
        if (version == null) return new int[0];
        String core = version.split("[-+]", 2)[0];
        String[] parts = core.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException e) {
                return new int[0];
            }
        }
        return out;
    }
}
