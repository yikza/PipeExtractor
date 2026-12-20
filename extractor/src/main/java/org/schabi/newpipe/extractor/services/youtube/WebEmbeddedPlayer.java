/*
 * SPDX-FileCopyrightText: 2025 NewPipe e.V. <https://newpipe-ev.de>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;
import com.grack.nanojson.JsonParserException;
import com.grack.nanojson.JsonWriter;

import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Request;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.localization.Localization;
import org.schabi.newpipe.extractor.utils.Parser;
import org.schabi.newpipe.extractor.utils.Utils;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Fallback player using YouTube's embedded player client ({@code WEB_EMBEDDED_PLAYER},
 * InnerTube client number 56).
 *
 * <p>
 * When the regular clients return {@code LOGIN_REQUIRED} with a "Sign in to confirm you're not
 * a bot" reason, the embedded player can still return playable formats and captions without
 * an account or a PO token. The flow mirrors yt-dlp's {@code web_embedded} client:
 * </p>
 *
 * <ol>
 *     <li>GET {@code /embed/<videoId>?html5=1} with a non-YouTube {@code Referer};</li>
 *     <li>extract {@code INNERTUBE_CONTEXT}, {@code INNERTUBE_CLIENT_VERSION}, {@code jsUrl}
 *     and {@code encryptedHostFlags} from the page, plus {@code Set-Cookie} headers;</li>
 *     <li>GET the player JS and extract {@code signatureTimestamp};</li>
 *     <li>POST to {@code /youtubei/v1/player?prettyPrint=false} with the embedded client
 *     context and {@code thirdParty.embedUrl}.</li>
 * </ol>
 */
public final class WebEmbeddedPlayer {

    static final String SOCS_COOKIE = "SOCS=CAI";
    static final String EMBED_BASE = "https://www.youtube.com/embed/";
    static final String PLAYER_URL =
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false";
    static final String YOUTUBE_ORIGIN = "https://www.youtube.com";
    private static final String EMBED_REFERER = "https://www.reddit.com/";
    static final String USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)";
    private static final String ACCEPT =
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";
    static final String ACCEPT_LANGUAGE = "en-gb,en;q=0.5";
    private static final String CLIENT_NUMBER = "56";

    private static final Pattern SIGNATURE_TIMESTAMP_PATTERN =
            Pattern.compile("(?:signatureTimestamp|sts)\\s*:\\s*(\\d{5,8})");

    private WebEmbeddedPlayer() {
    }

    /**
     * Parsed embed page context and player JavaScript, shared by the {@code web_embedded} and
     * {@code tv_samsung} fallback clients.
     */
    static final class EmbedAssets {
        @Nonnull
        final JsonObject client;
        @Nonnull
        final String clientVersion;
        @Nonnull
        final String jsUrl;
        @Nonnull
        final String playerJs;
        @Nullable
        final String encryptedHostFlags;
        @Nonnull
        final String visitorData;
        @Nonnull
        final String cookies;
        @Nullable
        final Integer signatureTimestamp;

        @SuppressWarnings("checkstyle:ParameterNumber")
        EmbedAssets(@Nonnull final JsonObject client,
                    @Nonnull final String clientVersion,
                    @Nonnull final String jsUrl,
                    @Nonnull final String playerJs,
                    @Nullable final String encryptedHostFlags,
                    @Nonnull final String visitorData,
                    @Nonnull final String cookies,
                    @Nullable final Integer signatureTimestamp) {
            this.client = client;
            this.clientVersion = clientVersion;
            this.jsUrl = jsUrl;
            this.playerJs = playerJs;
            this.encryptedHostFlags = encryptedHostFlags;
            this.visitorData = visitorData;
            this.cookies = cookies;
            this.signatureTimestamp = signatureTimestamp;
        }
    }

    /**
     * Fetches a player response using the {@code WEB_EMBEDDED_PLAYER} InnerTube client.
     *
     * @param downloader   the downloader used for all requests
     * @param localization the localization passed to the requests
     * @param videoId      the ID of the video to fetch the player response for
     * @return the parsed player response, which is guaranteed to have an {@code OK} playability
     *         status, streaming data and video details
     * @throws IOException         if a network error occurs
     * @throws ExtractionException if the embed page or the player response is unusable
     */
    @Nonnull
    public static JsonObject fetch(@Nonnull final Downloader downloader,
                                   @Nonnull final Localization localization,
                                   @Nonnull final String videoId)
            throws IOException, ExtractionException {
        final EmbedAssets assets = fetchEmbedAssets(downloader, localization, videoId);
        final JsonObject response = postEmbeddedPlayer(assets, downloader, localization, videoId);
        validateResponse(response, "Embedded player");
        applyNsigRewrite(response, assets.playerJs, assets.jsUrl);
        return response;
    }

    /**
     * Fetches and parses the embed page plus the player JavaScript referenced by it.
     */
    @Nonnull
    static EmbedAssets fetchEmbedAssets(@Nonnull final Downloader downloader,
                                        @Nonnull final Localization localization,
                                        @Nonnull final String videoId)
            throws IOException, ExtractionException {
        final Map<String, List<String>> embedHeaders = new LinkedHashMap<>();
        embedHeaders.put("User-Agent", List.of(USER_AGENT));
        embedHeaders.put("Accept-Language", List.of(ACCEPT_LANGUAGE));
        embedHeaders.put("Referer", List.of(EMBED_REFERER));
        embedHeaders.put("Cookie", List.of(SOCS_COOKIE));

        final Response embedResponse = executeGet(downloader,
                EMBED_BASE + videoId + "?html5=1", embedHeaders, localization);
        ensureSuccessful(embedResponse, "YouTube embed page");

        final String html = embedResponse.responseBody();
        final JsonObject context = jsonObjectAfter(html, "\"INNERTUBE_CONTEXT\":");
        if (context == null) {
            throw new ExtractionException("No INNERTUBE_CONTEXT found in embed page");
        }
        final JsonObject client = context.getObject("client");
        if (client == null) {
            throw new ExtractionException("No client found in embed page INNERTUBE_CONTEXT");
        }
        final String clientVersion = stringField(html, "INNERTUBE_CLIENT_VERSION");
        if (clientVersion == null) {
            throw new ExtractionException("No INNERTUBE_CLIENT_VERSION found in embed page");
        }
        String jsUrl = stringField(html, "jsUrl");
        if (jsUrl == null) {
            throw new ExtractionException("No jsUrl found in embed page");
        }
        jsUrl = jsUrl.replace("_es6_", "_");

        final JsonObject playerContextConfigs =
                jsonObjectAfter(html, "\"WEB_PLAYER_CONTEXT_CONFIGS\":");
        final JsonObject embeddedPlayerConfig = playerContextConfigs == null ? null
                : playerContextConfigs.getObject("WEB_PLAYER_CONTEXT_CONFIG_ID_EMBEDDED_PLAYER");
        final String encryptedHostFlags = embeddedPlayerConfig == null ? null
                : embeddedPlayerConfig.getString("encryptedHostFlags");
        final String visitorData = client.getString("visitorData", "");
        final String cookies = cookiesOf(embedResponse.responseHeaders());

        final String playerJs = fetchPlayerJs(downloader, jsUrl, localization);
        final Integer signatureTimestamp = extractSignatureTimestamp(playerJs);

        return new EmbedAssets(client, clientVersion, jsUrl, playerJs, encryptedHostFlags,
                visitorData, cookies, signatureTimestamp);
    }

    /**
     * POSTs the player request for the {@code WEB_EMBEDDED_PLAYER} client using the assets
     * already fetched from the embed page.
     */
    @Nonnull
    static JsonObject postEmbeddedPlayer(@Nonnull final EmbedAssets assets,
                                         @Nonnull final Downloader downloader,
                                         @Nonnull final Localization localization,
                                         @Nonnull final String videoId)
            throws IOException, ExtractionException {
        final JsonObject context = new JsonObject();
        final JsonObject client = new JsonObject(assets.client);
        context.put("client", client);

        // Apply fixed embedded-player context fields, as yt-dlp does in _extract_context.
        client.put("hl", "en");
        client.put("timeZone", "UTC");
        client.put("utcOffsetMinutes", 0);
        client.put("acceptHeader", ACCEPT);
        final JsonObject thirdParty = context.getObject("thirdParty", new JsonObject());
        thirdParty.put("embedUrl", EMBED_REFERER);
        context.put("thirdParty", thirdParty);

        final JsonObject contentPlaybackContext = new JsonObject();
        contentPlaybackContext.put("html5Preference", "HTML5_PREF_WANTS");
        if (assets.signatureTimestamp != null) {
            contentPlaybackContext.put("signatureTimestamp", assets.signatureTimestamp);
        }
        if (assets.encryptedHostFlags != null && !assets.encryptedHostFlags.isBlank()) {
            contentPlaybackContext.put("encryptedHostFlags", assets.encryptedHostFlags);
        }
        final JsonObject playbackContext = new JsonObject();
        playbackContext.put("contentPlaybackContext", contentPlaybackContext);

        final JsonObject body = new JsonObject();
        body.put("context", context);
        body.put("videoId", videoId);
        body.put("playbackContext", playbackContext);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        final Map<String, List<String>> playerHeaders = new LinkedHashMap<>();
        playerHeaders.put("Content-Type", List.of("application/json"));
        playerHeaders.put("User-Agent", List.of(USER_AGENT));
        playerHeaders.put("Accept", List.of("*/*"));
        playerHeaders.put("Accept-Language", List.of(ACCEPT_LANGUAGE));
        playerHeaders.put("Sec-Fetch-Mode", List.of("navigate"));
        playerHeaders.put("X-Youtube-Client-Name", List.of(CLIENT_NUMBER));
        playerHeaders.put("X-Youtube-Client-Version", List.of(assets.clientVersion));
        playerHeaders.put("Origin", List.of(YOUTUBE_ORIGIN));
        playerHeaders.put("Referer", List.of(EMBED_REFERER));
        playerHeaders.put("X-Goog-Visitor-Id", List.of(assets.visitorData));
        playerHeaders.put("Cookie", List.of(withSocsCookie(assets.cookies)));

        final byte[] bodyBytes = JsonWriter.string(body).getBytes(StandardCharsets.UTF_8);
        final Response playerResponse = executePost(downloader, PLAYER_URL, playerHeaders,
                bodyBytes, localization);
        ensureSuccessful(playerResponse, "YouTube embedded player response");
        return parseJsonResponse(playerResponse, "embedded player");
    }

    /**
     * Parses a JSON response body, wrapping parser failures in an {@link ExtractionException}.
     */
    @Nonnull
    static JsonObject parseJsonResponse(@Nonnull final Response response,
                                        @Nonnull final String what)
            throws ExtractionException {
        try {
            return JsonParser.object().from(response.responseBody());
        } catch (final JsonParserException e) {
            throw new ExtractionException("Could not parse " + what + " JSON response", e);
        }
    }

    /**
     * Validates that a player response is playable and contains at least one usable stream
     * source (formats, adaptive formats, HLS or DASH manifest).
     */
    static void validateResponse(@Nonnull final JsonObject response,
                                 @Nonnull final String what)
            throws ExtractionException {
        final JsonObject playabilityStatus = response.getObject("playabilityStatus");
        final String status = playabilityStatus == null ? null
                : playabilityStatus.getString("status");
        if (status == null || !status.equalsIgnoreCase("ok")) {
            final String reason = playabilityStatus == null ? null
                    : playabilityStatus.getString("reason");
            throw new ExtractionException(what + " returned status " + status
                    + (reason == null ? "" : ": \"" + reason + "\""));
        }
        if (response.getObject("streamingData") == null) {
            throw new ExtractionException(what + " response has no streamingData");
        }
        if (response.getObject("videoDetails") == null) {
            throw new ExtractionException(what + " response has no videoDetails");
        }
        if (!hasPlayableStreams(response)) {
            throw new ExtractionException(what + " response has no playable streams");
        }
    }

    /**
     * Returns whether a player response has formats, adaptive formats or a manifest URL.
     */
    static boolean hasPlayableStreams(@Nonnull final JsonObject response) {
        final JsonObject streamingData = response.getObject("streamingData");
        if (streamingData == null) {
            return false;
        }
        final JsonArray formats = streamingData.getArray("formats");
        if (formats != null && !formats.isEmpty()) {
            return true;
        }
        final JsonArray adaptiveFormats = streamingData.getArray("adaptiveFormats");
        if (adaptiveFormats != null && !adaptiveFormats.isEmpty()) {
            return true;
        }
        final String hlsManifestUrl = streamingData.getString("hlsManifestUrl");
        if (hlsManifestUrl != null && !hlsManifestUrl.isBlank()) {
            return true;
        }
        final String dashManifestUrl = streamingData.getString("dashManifestUrl");
        return dashManifestUrl != null && !dashManifestUrl.isBlank();
    }

    /**
     * Rewrites the {@code n} (nsig) parameter in stream URLs returned by a fallback player
     * when a {@link JsEvaluator} has been installed through {@link YoutubeEjs}. If no
     * evaluator is installed or anything goes wrong, the response is left untouched.
     *
     * <p>Only URLs present in the player response ({@code formats[].url},
     * {@code adaptiveFormats[].url}, {@code signatureCipher}/{@code cipher} URLs and
     * {@code hlsManifestUrl}/{@code dashManifestUrl}) are rewritten. HLS variant and segment
     * playlists fetched later are not rewritten; that is a known limitation.</p>
     *
     * @param response  the parsed player response
     * @param playerJs  the already fetched player JavaScript
     * @param playerUrl the player JS URL, used as the solver cache key
     */
    static void applyNsigRewrite(@Nonnull final JsonObject response,
                                 @Nonnull final String playerJs,
                                 @Nullable final String playerUrl) {
        final JsEvaluator evaluator = YoutubeEjs.getEvaluator();
        try {
            final JsonObject streamingData = response.getObject("streamingData");
            if (streamingData == null) {
                return;
            }
            final List<String> urls = new ArrayList<>();
            collectFormatUrls(streamingData.getArray("formats"), urls);
            collectFormatUrls(streamingData.getArray("adaptiveFormats"), urls);
            final String hlsManifestUrl = streamingData.getString("hlsManifestUrl");
            if (hlsManifestUrl != null && !hlsManifestUrl.isBlank()) {
                urls.add(hlsManifestUrl);
            }
            final String dashManifestUrl = streamingData.getString("dashManifestUrl");
            if (dashManifestUrl != null && !dashManifestUrl.isBlank()) {
                urls.add(dashManifestUrl);
            }

            final List<String> rawValues = new ArrayList<>();
            for (final String url : urls) {
                for (final String value : NsigUrls.values(url)) {
                    if (!rawValues.contains(value)) {
                        rawValues.add(value);
                    }
                }
            }
            if (rawValues.isEmpty()) {
                return;
            }

            final Map<String, String> solved = YoutubeEjs.solverFor(evaluator)
                    .solve(playerJs, YoutubeNsigSolver.playerCacheKey(playerUrl), rawValues);
            if (solved.isEmpty()) {
                return;
            }
            rewriteNValues(response, solved);
        } catch (final RuntimeException e) {
            // Best effort: keep the original response if rewriting fails.
        }
    }

    private static void collectFormatUrls(@Nullable final JsonArray formats,
                                          @Nonnull final List<String> urls) {
        if (formats == null) {
            return;
        }
        for (int i = 0; i < formats.size(); i++) {
            final Object item = formats.get(i);
            if (!(item instanceof JsonObject)) {
                continue;
            }
            final JsonObject format = (JsonObject) item;
            String url = format.getString("url");
            if (url == null || url.isBlank()) {
                url = cipherUrl(format);
            }
            if (url != null && !url.isBlank()) {
                urls.add(url);
            }
        }
    }

    @Nullable
    private static String cipherUrl(@Nonnull final JsonObject format) {
        final String cipherString = format.getString("signatureCipher",
                format.getString("cipher"));
        if (cipherString == null || cipherString.isBlank()) {
            return null;
        }
        try {
            return Parser.compatParseMap(cipherString).get("url");
        } catch (final RuntimeException e) {
            return null;
        }
    }

    private static void rewriteNValues(@Nonnull final Object node,
                                       @Nonnull final Map<String, String> nsig) {
        if (node instanceof JsonObject) {
            final JsonObject obj = (JsonObject) node;
            final List<String> keys = new ArrayList<>(obj.keySet());
            for (final String key : keys) {
                final Object value = obj.get(key);
                if (value instanceof String) {
                    final String text = (String) value;
                    final String rewritten = rewriteStringValue(text, nsig);
                    if (!rewritten.equals(text)) {
                        obj.put(key, rewritten);
                    }
                } else if (value instanceof JsonObject || value instanceof JsonArray) {
                    rewriteNValues(value, nsig);
                }
            }
        } else if (node instanceof JsonArray) {
            final JsonArray array = (JsonArray) node;
            for (int i = 0; i < array.size(); i++) {
                final Object value = array.get(i);
                if (value instanceof String) {
                    final String text = (String) value;
                    final String rewritten = rewriteStringValue(text, nsig);
                    if (!rewritten.equals(text)) {
                        array.set(i, rewritten);
                    }
                } else if (value instanceof JsonObject || value instanceof JsonArray) {
                    rewriteNValues(value, nsig);
                }
            }
        }
    }

    @Nonnull
    private static String rewriteStringValue(@Nonnull final String text,
                                             @Nonnull final Map<String, String> nsig) {
        if (looksLikeUrlWithN(text)) {
            return NsigUrls.rewrite(text, nsig);
        }
        if (looksLikeCipherValue(text)) {
            return rewriteCipherValue(text, nsig);
        }
        return text;
    }

    private static boolean looksLikeUrlWithN(@Nonnull final String text) {
        return (text.startsWith("https://") || text.startsWith("http://"))
                && (text.contains("n=") || text.contains("/n/"));
    }

    private static boolean looksLikeCipherValue(@Nonnull final String text) {
        return text.contains("url=")
                && (text.contains("s=") || text.contains("sp=") || text.contains("cipher="));
    }

    /**
     * Rewrites an {@code n} value inside a {@code signatureCipher}/{@code cipher} string
     * ({@code s=...&sp=sig&url=...}). The URL part may be percent-encoded; the rewritten URL is
     * encoded in the same shape so the existing cipher parser can decode it later.
     */
    @Nonnull
    private static String rewriteCipherValue(@Nonnull final String text,
                                             @Nonnull final Map<String, String> nsig) {
        final int urlAt = text.indexOf("url=");
        if (urlAt < 0) {
            return text;
        }
        final int valueStart = urlAt + "url=".length();
        final String prefix = text.substring(0, valueStart);
        final String rawUrl = text.substring(valueStart);
        final boolean encoded = !(rawUrl.startsWith("http://") || rawUrl.startsWith("https://"));
        final String decoded;
        try {
            decoded = encoded ? Utils.decodeUrlUtf8(rawUrl) : rawUrl;
        } catch (final RuntimeException e) {
            return text;
        }
        if (!(decoded.startsWith("http://") || decoded.startsWith("https://"))) {
            return text;
        }
        final String rewritten = NsigUrls.rewrite(decoded, nsig);
        if (rewritten.equals(decoded)) {
            return text;
        }
        if (encoded) {
            return prefix + URLEncoder.encode(rewritten, StandardCharsets.UTF_8);
        }
        return prefix + rewritten;
    }

    @Nonnull
    static Response executeGet(@Nonnull final Downloader downloader,
                               @Nonnull final String url,
                               @Nonnull final Map<String, List<String>> headers,
                               @Nonnull final Localization localization)
            throws IOException, ExtractionException {
        return downloader.execute(Request.newBuilder()
                .get(url)
                .headers(headers)
                .localization(localization)
                .automaticLocalizationHeader(false)
                .build());
    }

    @Nonnull
    static Response executePost(@Nonnull final Downloader downloader,
                                @Nonnull final String url,
                                @Nonnull final Map<String, List<String>> headers,
                                @Nonnull final byte[] body,
                                @Nonnull final Localization localization)
            throws IOException, ExtractionException {
        return downloader.execute(Request.newBuilder()
                .post(url, body)
                .headers(headers)
                .localization(localization)
                .automaticLocalizationHeader(false)
                .build());
    }

    static void ensureSuccessful(@Nonnull final Response response,
                                 @Nonnull final String what)
            throws ExtractionException {
        if (response.responseCode() < 200 || response.responseCode() > 299
                || response.responseBody().isEmpty()) {
            throw new ExtractionException("Could not fetch " + what + " (HTTP "
                    + response.responseCode() + ")");
        }
    }

    @Nonnull
    private static String fetchPlayerJs(@Nonnull final Downloader downloader,
                                        @Nonnull final String jsUrl,
                                        @Nonnull final Localization localization)
            throws IOException, ExtractionException {
        final String url = jsUrl.startsWith("http") ? jsUrl : YOUTUBE_ORIGIN + jsUrl;
        final Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("User-Agent", List.of(USER_AGENT));
        headers.put("Cookie", List.of(SOCS_COOKIE));
        final Response response = executeGet(downloader, url, headers, localization);
        if (response.responseCode() < 200 || response.responseCode() > 299
                || response.responseBody().isEmpty()) {
            throw new ExtractionException("Could not fetch embedded player JS (HTTP "
                    + response.responseCode() + ")");
        }
        return response.responseBody();
    }

    @Nullable
    private static Integer extractSignatureTimestamp(@Nonnull final String playerJs) {
        final Matcher matcher = SIGNATURE_TIMESTAMP_PATTERN.matcher(playerJs);
        if (matcher.find()) {
            try {
                return Integer.valueOf(matcher.group(1));
            } catch (final NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    /**
     * Reads a plain {@code "KEY":"value"} string field from an HTML page.
     *
     * @param html the HTML page
     * @param key  the field name
     * @return the field value, or {@code null} if the field is absent
     */
    @Nullable
    static String stringField(@Nonnull final String html, @Nonnull final String key) {
        final Matcher matcher = Pattern.compile("\"" + key + "\":\"([^\"]+)\"")
                .matcher(html);
        return matcher.find() ? matcher.group(1) : null;
    }

    /**
     * Finds the first JSON object after a marker in an HTML page, correctly skipping braces
     * inside strings and escaped quotes, and parses it.
     *
     * @param html   the HTML page
     * @param marker the marker to search for
     * @return the parsed JSON object, or {@code null} if not found or invalid
     */
    @Nullable
    static JsonObject jsonObjectAfter(@Nonnull final String html, @Nonnull final String marker) {
        final int markerAt = html.indexOf(marker);
        if (markerAt < 0) {
            return null;
        }
        final int start = html.indexOf('{', markerAt + marker.length());
        if (start < 0) {
            return null;
        }

        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int end = -1;
        for (int i = start; i < html.length(); i++) {
            final char c = html.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    end = i + 1;
                    break;
                }
            }
        }
        if (end < 0) {
            return null;
        }

        try {
            return JsonParser.object().from(html.substring(start, end));
        } catch (final JsonParserException e) {
            return null;
        }
    }

    /**
     * Converts the {@code Set-Cookie} response headers into a request {@code Cookie} header
     * value, keeping only the first occurrence of each cookie name.
     *
     * @param headers the response headers
     * @return the cookie header value, or an empty string if there are no cookies
     */
    @Nonnull
    static String cookiesOf(@Nullable final Map<String, List<String>> headers) {
        if (headers == null) {
            return "";
        }
        final Map<String, String> cookies = new LinkedHashMap<>();
        for (final Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().equalsIgnoreCase("set-cookie")
                    || entry.getValue() == null) {
                continue;
            }
            for (final String raw : entry.getValue()) {
                final int semicolon = raw.indexOf(';');
                final String pair = (semicolon < 0 ? raw : raw.substring(0, semicolon)).trim();
                final int equals = pair.indexOf('=');
                if (equals > 0) {
                    final String name = pair.substring(0, equals).trim();
                    if (!name.isEmpty()) {
                        cookies.putIfAbsent(name, pair);
                    }
                }
            }
        }
        return String.join("; ", cookies.values());
    }

    /**
     * Prepends yt-dlp's guest consent cookie ({@code SOCS=CAI}) to the cookies received from
     * the embed page, without duplicating an existing {@code SOCS} cookie.
     */
    @Nonnull
    static String withSocsCookie(@Nullable final String cookies) {
        if (cookies == null || cookies.isBlank()) {
            return SOCS_COOKIE;
        }
        for (final String part : cookies.split(";")) {
            final String pair = part.trim();
            if (pair.startsWith("SOCS=")) {
                return cookies;
            }
        }
        return SOCS_COOKIE + "; " + cookies;
    }
}
