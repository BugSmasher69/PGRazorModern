package dev.pgrazor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * Minimal HTTPS client for nycpokemap.com quest data. Built on {@link HttpURLConnection}
 * with no third-party dependencies.
 *
 * <p>Talks to a single endpoint: {@code GET quests.php?quests[]=2,0,1301&time={epochMs}}.
 * It never sends credentials, never activates a game session, and never logs raw server bodies.
 * All methods are synchronous and must be called off the main thread; a single instance is
 * owned by the UI and {@link #cancel()} aborts the in-flight call.
 */
public final class RareCandyClient {
    private static final String BASE = "https://nycpokemap.com";
    private static final String QUEST_PATH = "/quests.php";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MAX_RESPONSE_BYTES = 2 * 1024 * 1024;
    private static final String USER_AGENT = "PGRazor/0.1 (+https://github.com/jpitty03/PGRazor)";

    /** Raised for every network failure with a user-safe message and no raw server content. */
    public static class QuestException extends Exception {
        public final int status;

        public QuestException(String message) { this(message, 0); }

        public QuestException(String message, int status) {
            super(message);
            this.status = status;
        }
    }

    private volatile HttpURLConnection connection;
    private final Object requestLock = new Object();
    private long epoch;

    /** Aborts the connection currently in flight, if any; the blocked call fails with a safe message. */
    public void cancel() {
        HttpURLConnection current;
        synchronized (requestLock) { epoch++; current = connection; }
        if (current != null) { try { current.disconnect(); } catch (Exception ignored) { } }
    }

    /**
     * Fetches the current Rare Candy quests from nycpokemap.
     * Call off the UI thread.
     *
     * @return immutable snapshot of the parsed response; never {@code null}
     */
    public RareCandyData.Snapshot fetch() throws Exception {
        long requestEpoch;
        synchronized (requestLock) { requestEpoch = epoch; }
        long now = System.currentTimeMillis();

        // Build the URL: quests[]=2,0,1301 (Rare Candy) + time cache-buster
        String url = BASE + QUEST_PATH
            + "?quests[]=" + URLEncoder.encode("2,0,1301", "UTF-8")
            + "&time=" + now;

        URL endpoint = new URL(url);
        if (!"https".equalsIgnoreCase(endpoint.getProtocol()))
            throw new QuestException("A secure connection is required.");

        HttpURLConnection http = (HttpURLConnection) endpoint.openConnection();
        synchronized (requestLock) { checkActive(requestEpoch); connection = http; }
        try {
            http.setConnectTimeout(CONNECT_TIMEOUT_MS);
            http.setReadTimeout(READ_TIMEOUT_MS);
            // The endpoint contract is fixed HTTPS. Do not let HttpURLConnection follow a redirect
            // (possibly to another host or plain HTTP) before the explicit redirect check below.
            http.setInstanceFollowRedirects(false);
            http.setRequestMethod("GET");
            http.setDoOutput(false);
            http.setRequestProperty("Accept", "application/json");
            http.setRequestProperty("User-Agent", USER_AGENT);
            http.setRequestProperty("Referer", BASE + "/");

            int code = http.getResponseCode();
            if (code >= 300 && code < 400)
                throw new QuestException("The quest service redirected the request.", code);
            if (code == 429)
                throw new QuestException("Too many requests. Please wait before refreshing.", code);
            if (code < 200 || code >= 300)
                throw new QuestException("The quest service is unavailable (HTTP " + code + ").", code);

            byte[] bytes;
            try (InputStream in = http.getInputStream()) { bytes = readBounded(in); }
            synchronized (requestLock) { checkActive(requestEpoch); }

            String body = new String(bytes, StandardCharsets.UTF_8);
            return RareCandyData.parse(body, System.currentTimeMillis());
        } catch (SocketTimeoutException e) {
            throw new QuestException("The quest service timed out. Please retry.");
        } catch (IOException e) {
            synchronized (requestLock) { checkActive(requestEpoch); }
            throw new QuestException("Could not reach the quest service.");
        } finally {
            try { http.disconnect(); } catch (Exception ignored) { }
            if (connection == http) connection = null;
        }
    }

    private void checkActive(long requestEpoch) throws QuestException {
        if (epoch != requestEpoch || Thread.currentThread().isInterrupted())
            throw new QuestException("Request cancelled.");
    }

    private static byte[] readBounded(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int count;
        while ((count = stream.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Interrupted");
            if (out.size() + count > MAX_RESPONSE_BYTES) throw new IOException("Response too large");
            out.write(buffer, 0, count);
        }
        return out.toByteArray();
    }
}
