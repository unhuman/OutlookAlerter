package com.unhuman.outlookalerter.util;

import java.awt.Desktop;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opens meeting join URLs, preferring the native meeting app over the browser.
 *
 * Zoom https join links (https://host.zoom.us/j/123?pwd=x) are opened by the browser, which hands
 * off to the Zoom client and then leaves a leftover tab behind (often redirected to a marketing
 * page). To avoid that, such links are rewritten to Zoom's {@code zoommtg://} URL scheme, which
 * the OS routes straight to the Zoom client (on macOS via the {@code open} command, because
 * Desktop.browse would send it to the web browser). If the native launch fails (e.g. Zoom is not
 * installed), the original URL is opened in the browser as before.
 *
 * Zoom personal links (https://host.zoom.us/my/name) carry no meeting number, which
 * {@code zoommtg://} requires. Zoom's web server answers them with a redirect to the equivalent
 * /j/ID link, so the launcher asks for that redirect (one request, off the calling thread) and
 * converts the result. If the lookup fails or times out, the link opens in the browser.
 */
public final class MeetingLauncher {

    /** Opens a URI with the OS default handler; a seam so tests need not launch anything. */
    @FunctionalInterface
    public interface UriOpener {
        void open(URI uri) throws Exception;
    }

    /**
     * Zoom join/start links: https://[sub.]zoom.us/j/ID, /s/ID or /w/ID (also zoomgov.com),
     * with an optional query string (pwd, tk, ...) and fragment.
     */
    private static final Pattern ZOOM_URL = Pattern.compile(
            "^https?://((?:[\\w-]+\\.)*(?:zoom\\.us|zoomgov\\.com))/([jsw])/(\\d+)/?(?:\\?([^#]*))?(?:#.*)?$",
            Pattern.CASE_INSENSITIVE);

    /** Zoom personal links: https://[sub.]zoom.us/my/name (also zoomgov.com). */
    private static final Pattern ZOOM_PERSONAL_URL = Pattern.compile(
            "^https?://(?:[\\w-]+\\.)*(?:zoom\\.us|zoomgov\\.com)/my/[\\w.\\-]+/?(?:\\?([^#]*))?(?:#.*)?$",
            Pattern.CASE_INSENSITIVE);

    /** How long to wait for Zoom to answer a personal-link lookup before using the browser. */
    private static final int RESOLVE_TIMEOUT_MS = 3000;

    /** Returns the redirect target (Location) of a URL, or null if it does not redirect. */
    @FunctionalInterface
    public interface RedirectResolver {
        String resolve(String url) throws Exception;
    }

    private static final UriOpener DEFAULT_OPENER = uri -> {
        if (usesSystemOpenCommand(uri, System.getProperty("os.name"))) {
            openWithMacOpenCommand(uri);
        } else {
            Desktop.getDesktop().browse(uri);
        }
    };
    private static final RedirectResolver DEFAULT_RESOLVER = MeetingLauncher::fetchRedirectTarget;
    private static final Executor DEFAULT_BACKGROUND = task -> {
        Thread t = new Thread(task, "MeetingLauncher");
        t.setDaemon(true);
        t.start();
    };

    private static volatile UriOpener opener = DEFAULT_OPENER;
    private static volatile RedirectResolver resolver = DEFAULT_RESOLVER;
    private static volatile Executor background = DEFAULT_BACKGROUND;

    private MeetingLauncher() { }

    /**
     * Opens a meeting URL, using the native app's URL scheme when one is known and falling back
     * to the original (browser) URL if that fails.
     *
     * Zoom personal links need a network lookup first, so they are opened on a background thread
     * and any failure there is logged rather than thrown.
     *
     * @throws Exception if the URL could not be opened at all
     */
    public static void open(String url) throws Exception {
        if (isZoomPersonalLink(url)) {
            background.execute(() -> {
                try {
                    openWithFallback(url, resolvePersonalLink(url));
                } catch (Exception e) {
                    LogManager.getInstance().error(LogCategory.GENERAL,
                            "Failed to open meeting URL: " + e.getMessage(), e);
                }
            });
            return;
        }
        openWithFallback(url, toNativeAppUrl(url));
    }

    private static void openWithFallback(String url, String nativeUrl) throws Exception {
        if (nativeUrl != null) {
            try {
                opener.open(new URI(nativeUrl));
                return;
            } catch (Exception e) {
                LogManager.getInstance().warn(LogCategory.GENERAL,
                        "Native meeting app launch failed (" + e.getMessage() + "); falling back to browser");
            }
        }
        opener.open(new URI(url));
    }

    /**
     * Converts a meeting URL into the native app's URL scheme.
     *
     * @return the native-scheme URL, or null if the URL is not a recognised convertible link
     *         (e.g. Teams links or non-meeting URLs; Zoom personal links need {@link #open})
     */
    public static String toNativeAppUrl(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = ZOOM_URL.matcher(url.trim());
        if (!m.matches()) {
            return null;
        }
        String host = m.group(1).toLowerCase();
        String action = "s".equalsIgnoreCase(m.group(2)) ? "start" : "join";
        String query = m.group(4);
        StringBuilder sb = new StringBuilder("zoommtg://").append(host)
                .append("/").append(action)
                .append("?action=").append(action)
                .append("&confno=").append(m.group(3));
        if (query != null && !query.isEmpty()) {
            sb.append("&").append(query);
        }
        return sb.toString();
    }

    /**
     * Whether a URI must be opened with the macOS {@code open} command rather than
     * {@link Desktop#browse}. On macOS, Desktop.browse hands every URI to the default web
     * browser, whatever its scheme — so a zoommtg:// link lands in a browser tab (with an
     * "allow this site to open Zoom?" prompt) instead of going to the Zoom app. {@code open}
     * asks LaunchServices for the app registered for the scheme, which is what we want for
     * anything that is not a web link.
     */
    static boolean usesSystemOpenCommand(URI uri, String osName) {
        String scheme = uri.getScheme();
        boolean webLink = "http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme);
        return !webLink && osName != null && osName.toLowerCase().contains("mac");
    }

    /** Opens a URI via /usr/bin/open; throws if no app is registered for it or open fails. */
    private static void openWithMacOpenCommand(URI uri) throws Exception {
        Process process = new ProcessBuilder("/usr/bin/open", uri.toString())
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new java.io.IOException("open timed out");
        }
        if (process.exitValue() != 0) {
            throw new java.io.IOException("open exited with code " + process.exitValue());
        }
    }

    /** Returns true for Zoom personal links (https://host.zoom.us/my/name). */
    public static boolean isZoomPersonalLink(String url) {
        return url != null && ZOOM_PERSONAL_URL.matcher(url.trim()).matches();
    }

    /**
     * Resolves a Zoom personal link to a native-scheme URL by asking Zoom where it redirects.
     *
     * @return the native-scheme URL, or null if the link could not be resolved to a meeting number
     */
    static String resolvePersonalLink(String url) {
        Matcher personal = ZOOM_PERSONAL_URL.matcher(url.trim());
        if (!personal.matches()) {
            return null;
        }
        try {
            String location = resolver.resolve(url.trim());
            if (location == null) {
                return null;
            }
            String target = new URI(url.trim()).resolve(location.trim()).toString();
            Matcher m = ZOOM_URL.matcher(target);
            if (!m.matches()) {
                return null;
            }
            // Keep the redirect's parameters (minus Zoom's web-tracking ones) and add any from
            // the original link (e.g. pwd) that the redirect did not carry over.
            Map<String, String> params = new LinkedHashMap<>();
            addParams(params, m.group(4));
            addParams(params, personal.group(1));
            String base = target.replaceFirst("[?#].*$", "");
            return toNativeAppUrl(params.isEmpty() ? base : base + "?" + String.join("&", params.values()));
        } catch (Exception e) {
            LogManager.getInstance().warn(LogCategory.GENERAL,
                    "Could not resolve Zoom personal link (" + e.getMessage() + "); falling back to browser");
            return null;
        }
    }

    /** Adds name=value pairs from a query string, first occurrence wins, skipping _x_zm_* tracking params. */
    private static void addParams(Map<String, String> params, String query) {
        if (query == null || query.isEmpty()) {
            return;
        }
        for (String pair : query.split("&")) {
            String name = pair.split("=", 2)[0];
            if (!name.isEmpty() && !name.startsWith("_x_zm_")) {
                params.putIfAbsent(name, pair);
            }
        }
    }

    /** Requests the URL without following redirects and returns its Location header, if any. */
    private static String fetchRedirectTarget(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URI(url).toURL().openConnection();
        try {
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(RESOLVE_TIMEOUT_MS);
            conn.setReadTimeout(RESOLVE_TIMEOUT_MS);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            int status = conn.getResponseCode();
            return status >= 300 && status < 400 ? conn.getHeaderField("Location") : null;
        } finally {
            conn.disconnect();
        }
    }

    /** Replaces the opener (tests only). Pass null to restore the default. */
    public static void setOpenerForTesting(UriOpener testOpener) {
        opener = testOpener != null ? testOpener : DEFAULT_OPENER;
    }

    /**
     * Replaces the personal-link redirect lookup and runs it on the calling thread (tests only).
     * Pass null to restore the default network lookup on a background thread.
     */
    public static void setResolverForTesting(RedirectResolver testResolver) {
        resolver = testResolver != null ? testResolver : DEFAULT_RESOLVER;
        background = testResolver != null ? Runnable::run : DEFAULT_BACKGROUND;
    }
}
