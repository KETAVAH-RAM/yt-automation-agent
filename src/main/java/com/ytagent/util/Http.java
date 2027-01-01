package com.ytagent.util;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Collectors;

public final class Http {
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(20))
            .build();

    public static class HttpException extends IllegalStateException {
        public final int status;

        public HttpException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private Http() {}

    public static String query(Map<String, ?> params) {
        return params.entrySet().stream()
                .filter(e -> e.getValue() != null)
                .map(e -> e.getKey() + "=" + URLEncoder.encode(String.valueOf(e.getValue()), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }

    private static String redact(String url) { return url.replaceAll("key=[^&]+", "key=***"); }

    public static JsonNode getJson(String url, Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60)).GET();
        if (headers != null) headers.forEach(b::header);
        HttpResponse<String> r = send(b.build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() >= 400) {
            throw new HttpException(r.statusCode(), "HTTP " + r.statusCode() + " from " + redact(url) + ": " + head(r.body()));
        }
        return Json.parse(r.body());
    }

    /** POSTs JSON; retries rate limits (429) and server errors with backoff. */
    public static JsonNode postJson(String url, Map<String, String> headers, JsonNode body, Duration timeout) {
        return postJson(url, headers, body, timeout, 3);
    }

    public static JsonNode postJson(String url, Map<String, String> headers, JsonNode body, Duration timeout, int maxRetries) {
        for (int attempt = 0; ; attempt++) {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)));
            headers.forEach(b::header);
            HttpResponse<String> r = send(b.build(), HttpResponse.BodyHandlers.ofString());
            int s = r.statusCode();
            if ((s == 429 || s >= 500) && attempt < maxRetries) {
                long wait = r.headers().firstValue("retry-after").map(v -> {
                    try { return Long.parseLong(v.strip()); } catch (NumberFormatException e) { return 0L; }
                }).orElse(0L);
                sleep(Math.min(60, Math.max(wait, 5L << attempt)));
                continue;
            }
            if (s >= 400) throw new HttpException(s, "HTTP " + s + " from " + redact(url) + ": " + head(r.body()));
            return Json.parse(r.body());
        }
    }

    public static void download(String url, Path target) { download(url, target, Map.of(), Duration.ofMinutes(5)); }

    public static void download(String url, Path target, Map<String, String> headers, Duration timeout) {
        downloadWithHeaders(url, target, headers, timeout);
    }

    /** Downloads to target and returns the response headers (e.g. Pollinations' public "Link" URL). */
    public static java.net.http.HttpHeaders downloadWithHeaders(String url, Path target, Map<String, String> headers, Duration timeout) {
        try {
            Files.createDirectories(target.getParent());
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
                    .header("User-Agent", "Mozilla/5.0 ytagent").GET();
            headers.forEach(b::header);
            Path part = target.resolveSibling(target.getFileName() + ".part");
            HttpResponse<Path> r = send(b.build(), HttpResponse.BodyHandlers.ofFile(part));
            if (r.statusCode() >= 400) {
                String detail = "";
                try {
                    String body = Files.readString(part);
                    detail = ": " + head(body);
                } catch (IOException | RuntimeException ignored) {
                    // binary or unreadable error body
                }
                Files.deleteIfExists(part);
                throw new HttpException(r.statusCode(), "HTTP " + r.statusCode() + " downloading " + redact(url) + detail);
            }
            Files.move(part, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            return r.headers();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static <T> HttpResponse<T> send(HttpRequest req, HttpResponse.BodyHandler<T> handler) {
        try {
            return CLIENT.send(req, handler);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long seconds) {
        try {
            Thread.sleep(seconds * 1000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String head(String s) { return s == null ? "" : s.substring(0, Math.min(400, s.length())); }

    /** True if the file starts with a JPEG/PNG/WEBP signature. */
    public static boolean isImage(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] b = in.readNBytes(12);
            if (b.length < 12) return false;
            boolean jpg = (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
            boolean png = (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G';
            boolean webp = b[0] == 'R' && b[1] == 'I' && b[8] == 'W' && b[9] == 'E';
            return jpg || png || webp;
        } catch (IOException e) {
            return false;
        }
    }
}
