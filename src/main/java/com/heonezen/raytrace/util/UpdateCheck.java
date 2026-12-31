package com.heonezen.raytrace.util;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Checks the published version file for a newer build. The request runs on its own daemon thread with a hard timeout, so a
// slow or unreachable host never delays startup or a tick; every outcome is one line and nothing else.
public final class UpdateCheck {

    public static final String URL = "https://raw.githubusercontent.com/mishakorzik/Raytrace/refs/heads/undefined/data.json";
    private static final int TIMEOUT_MILLIS = 10_000;
    // The only field read from data.json. A regex keeps this free of a JSON library on every loader.
    private static final Pattern VERSION = Pattern.compile("\"version\"\\s*:\\s*\"([^\"]+)\"");

    private UpdateCheck() {}

    // Starts the check and returns at once. info gets the "no update" line, warning the other two.
    public static void check(String currentVersion, Consumer<String> info, Consumer<String> warning) {
        Thread thread = new Thread(() -> {
            try {
                String latest = fetch();
                int behind = behind(currentVersion, latest);
                if (behind > 0) {
                    warning.accept("You are " + behind + " builds behind the latest version");
                } else {
                    info.accept("No update found");
                }
            } catch (Throwable throwable) {
                warning.accept("Failed to check for updates");
            }
        }, "Raytrace update check");
        thread.setDaemon(true);
        thread.start();
    }

    // The version field of data.json, or an exception when the request fails or the file has no version.
    private static String fetch() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(URL).toURL().openConnection();
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        connection.setRequestMethod("GET");
        connection.setUseCaches(false);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "Mozilla/5.0 (compatible; Raytrace; +https://github.com/mishakorzik/Raytrace)");
        try {
            int code = connection.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new IOException("HTTP " + code);
            }
            StringBuilder body = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    body.append(line).append('\n');
                }
            }
            Matcher matcher = VERSION.matcher(body);
            if (!matcher.find()) {
                throw new IOException("no version field in data.json");
            }
            return matcher.group(1).trim();
        } finally {
            connection.disconnect();
        }
    }

    // How many builds the current version is behind the latest one, or 0 when it is up to date or ahead.
    private static int behind(String current, String latest) {
        int[] a = parse(current);
        int[] b = parse(latest);
        if (a == null || b == null) {
            return 0;
        }
        for (int i = 0; i < 3; i++) {
            if (b[i] == a[i]) {
                continue;
            }
            if (b[i] < a[i]) {
                return 0;
            }
            // A newer major or minor: the patch difference alone would be meaningless.
            return i == 2 ? b[2] - a[2] : 1;
        }
        return 0;
    }

    // "1.0.8" -> [1, 0, 8]; null when the text has no number at all.
    private static int[] parse(String version) {
        if (version == null) {
            return null;
        }
        int[] numbers = new int[3];
        int count = 0;
        for (String part : version.trim().split("[^0-9]+")) {
            if (part.isEmpty()) {
                continue;
            }
            if (count == 3) {
                break;
            }
            try {
                numbers[count++] = Integer.parseInt(part);
            } catch (NumberFormatException exception) {
                return null;
            }
        }
        return count == 0 ? null : numbers;
    }
}
