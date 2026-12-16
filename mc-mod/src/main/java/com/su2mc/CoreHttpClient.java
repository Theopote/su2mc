package com.su2mc;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;

/**
 * Pure HTTP IO + pairing file discovery — extracted from {@link SyncBridge}.
 * Business success/error callbacks stay on the bridge.
 */
final class CoreHttpClient {
    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    CoreHttpClient() {}

    /** One-shot retry on keep-alive drops (ClosedChannel / Connection reset) before surfacing failure. */
    JsonObject sendHttp(URI uri, String requestToken, JsonObject body, int timeoutSec, boolean allowRetry) throws Exception {
        try {
            // Do not set Connection: close — Java HttpClient treats it as a restricted header
            // and fails every request ("restricted header name: Connection").
            HttpRequest.Builder b = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header("Authorization", "Bearer " + requestToken);
            if (body != null) b.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            else b.GET();
            HttpResponse<String> response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                String raw = response.body() == null ? "" : response.body();
                String code = null;
                String message = raw;
                try {
                    JsonObject parsed = JsonParser.parseString(raw).getAsJsonObject();
                    if (parsed.has("code") && parsed.get("code").isJsonPrimitive())
                        code = parsed.get("code").getAsString();
                    if (parsed.has("error") && parsed.get("error").isJsonPrimitive())
                        message = parsed.get("error").getAsString();
                } catch (Exception ignored) {
                    /* non-JSON bodies keep raw text */
                }
                throw new SyncBridge.CoreHttpException(response.statusCode(), code, message);
            }
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (Exception e) {
            if (allowRetry && isTransientTransport(e)) return sendHttp(uri, requestToken, body, timeoutSec, false);
            throw e;
        }
    }

    static boolean isTransientTransport(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String name = t.getClass().getSimpleName();
            // J-02: do not treat HttpTimeout as retryable — POST may have already applied.
            if (name.contains("ClosedChannel") || name.contains("ConnectionReset"))
                return true;
            String msg = t.getMessage();
            if (msg != null) {
                String lower = msg.toLowerCase(Locale.ROOT);
                if (lower.contains("connection reset") || lower.contains("broken pipe") || lower.contains("closed channel"))
                    return true;
            }
        }
        return false;
    }

    static String httpErrorDetail(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof SyncBridge.CoreHttpException http)
                return "HTTP " + http.status() + ": " + http.errorMessage()
                        + (http.code() != null ? " {\"code\":\"" + http.code() + "\"}" : "");
        }
        return SyncBridge.concise(error);
    }

    static Path findPairingFile() {
        // GameTest / CI: isolate from the developer's real ~/.su2mc/connection.json.
        String override = System.getenv("SU2MC_PAIRING_HOME");
        if (override == null || override.isBlank())
            override = System.getProperty("su2mc.pairing.home");
        if (override != null && !override.isBlank()) {
            Path isolated = Path.of(override, ".su2mc", "connection.json");
            return Files.isRegularFile(isolated) ? isolated : null;
        }
        LinkedHashSet<String> homes = new LinkedHashSet<>();
        homes.add(System.getenv("USERPROFILE"));
        homes.add(System.getProperty("user.home"));
        homes.add(System.getenv("HOME"));
        Path newest = null;
        for (String home : homes) {
            if (home == null || home.isBlank()) continue;
            Path candidate = Path.of(home, ".su2mc", "connection.json");
            if (!Files.isRegularFile(candidate)) continue;
            try {
                if (newest == null || Files.getLastModifiedTime(candidate).compareTo(Files.getLastModifiedTime(newest)) > 0)
                    newest = candidate;
            } catch (IOException e) { SU2MC.LOGGER.warn("Cannot inspect SU2MC pairing file {}", candidate, e); }
        }
        return newest;
    }

    static String pairingPathHint() {
        String override = System.getenv("SU2MC_PAIRING_HOME");
        if (override == null || override.isBlank())
            override = System.getProperty("su2mc.pairing.home");
        if (override != null && !override.isBlank())
            return Path.of(override, ".su2mc", "connection.json").toString();
        String home = System.getenv("USERPROFILE");
        if (home == null || home.isBlank()) home = System.getProperty("user.home");
        if (home == null || home.isBlank()) home = ".";
        return Path.of(home, ".su2mc", "connection.json").toString();
    }
}
