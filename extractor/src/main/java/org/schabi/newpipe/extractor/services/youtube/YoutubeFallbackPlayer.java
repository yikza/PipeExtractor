/*
 * SPDX-FileCopyrightText: 2026 eytb contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonWriter;

import org.schabi.newpipe.extractor.downloader.Downloader;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ExtractionException;
import org.schabi.newpipe.extractor.localization.Localization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Fallback player client chain, mirroring yt-dlp's {@code _DEFAULT_CLIENTS} plus the embedded
 * fallback:
 *
 * <ol>
 *     <li>{@code web_embedded} (client 56): primary fallback for gated videos, itag 18 + HLS;</li>
 *     <li>{@code tv_samsung} (TVHTML5 5.20260707, client 7): direct-URL adaptive formats without
 *     a PO token;</li>
 *     <li>{@code visionos} (VISIONOS 1.02, client 101): HLS-only manifest fallback.</li>
 * </ol>
 *
 * <p>Dead clients documented by yt-dlp ({@code android_vr}, {@code ios}, {@code tv},
 * {@code mweb}) are intentionally absent. Old clients removed upstream
 * ({@code ANDROID}, {@code IOS}, {@code WEB_EMBEDDED_PLAYER} other versions, {@code TVHTML5}
 * 7.20260707) are not used either.</p>
 *
 * <p>The {@code web_embedded} and {@code tv_samsung} clients share the embed page and player
 * JavaScript fetched once per video; {@code n} (nsig) values in returned URLs are rewritten
 * through {@link YoutubeEjs}/{@link YoutubeNsigSolver} exactly like {@link WebEmbeddedPlayer}.</p>
 */
public final class YoutubeFallbackPlayer {

    static final String CLIENT_WEB_EMBEDDED = "web_embedded";
    static final String CLIENT_TV_SAMSUNG = "tv_samsung";
    static final String CLIENT_VISIONOS = "visionos";

    /** Ordered fallback clients; old dead clients must never appear here. */
    static final List<String> CLIENT_ORDER =
            List.of(CLIENT_WEB_EMBEDDED, CLIENT_TV_SAMSUNG, CLIENT_VISIONOS);

    // tv_samsung: exact InnerTube client dict from yt-dlp _base.py:384
    static final String TV_SAMSUNG_CLIENT_NAME = "TVHTML5";
    static final String TV_SAMSUNG_CLIENT_VERSION = "5.20260707";
    static final String TV_SAMSUNG_CLIENT_NUMBER = "7";
    static final String TV_SAMSUNG_DEVICE_MAKE = "Samsung";
    static final String TV_SAMSUNG_DEVICE_MODEL = "UKS9800";
    static final String TV_SAMSUNG_OS_NAME = "Tizen";
    static final String TV_SAMSUNG_OS_VERSION = "2.4.0";
    static final String TV_SAMSUNG_USER_AGENT =
            "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 "
                    + "(KHTML, like Gecko) Version/2.4.0 TV Safari/538.1";

    // visionos: exact InnerTube client dict from yt-dlp _base.py:313
    static final String VISIONOS_CLIENT_NAME = "VISIONOS";
    static final String VISIONOS_CLIENT_VERSION = "1.02";
    static final String VISIONOS_CLIENT_NUMBER = "101";
    static final String VISIONOS_DEVICE_MAKE = "Apple";
    static final String VISIONOS_DEVICE_MODEL = "RealityDevice17,1";
    static final String VISIONOS_OS_NAME = "visionOS";
    static final String VISIONOS_OS_VERSION = "26.5.23O471";
    static final String VISIONOS_USER_AGENT =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 "
                    + "(KHTML, like Gecko) Version/26.0 Safari/605.1.15";

    static final String VISIONOS_API_BASE = YoutubeParsingHelper.YOUTUBEI_V1_GAPIS_URL;
    static final String VISIONOS_ORIGIN = "https://youtubei.googleapis.com";

    private YoutubeFallbackPlayer() {
    }

    /**
     * Runs the fallback client chain and returns the first valid playable player response.
     * URLs in the returned response have their {@code n} values rewritten when a
     * {@link JsEvaluator} is installed.
     *
     * @param downloader   the downloader used for all requests
     * @param localization the localization passed to the requests
     * @param videoId      the video ID to fetch
     * @return a valid playable player response
     * @throws IOException         never thrown directly (kept for call-site compatibility)
     * @throws ExtractionException if every fallback client failed; the individual client
     *                             failures are attached as suppressed exceptions
     */
    @Nonnull
    public static JsonObject fetch(@Nonnull final Downloader downloader,
                                   @Nonnull final Localization localization,
                                   @Nonnull final String videoId)
            throws IOException, ExtractionException {
        final List<Throwable> failures = new ArrayList<>();

        WebEmbeddedPlayer.EmbedAssets assets = null;
        try {
            assets = WebEmbeddedPlayer.fetchEmbedAssets(downloader, localization, videoId);
        } catch (final Exception e) {
            failures.add(clientFailure(CLIENT_WEB_EMBEDDED, e));
        }

        if (assets != null) {
            try {
                return fetchWebEmbedded(assets, downloader, localization, videoId);
            } catch (final Exception e) {
                failures.add(clientFailure(CLIENT_WEB_EMBEDDED, e));
            }
        }

        try {
            return fetchTvSamsung(downloader, localization, videoId, assets);
        } catch (final Exception e) {
            failures.add(clientFailure(CLIENT_TV_SAMSUNG, e));
        }

        try {
            return fetchVisionOs(downloader, localization, videoId, assets);
        } catch (final Exception e) {
            failures.add(clientFailure(CLIENT_VISIONOS, e));
        }

        final ExtractionException chainFailure = new ExtractionException(
                "All fallback player clients failed: " + String.join(", ", CLIENT_ORDER));
        for (final Throwable failure : failures) {
            chainFailure.addSuppressed(failure);
        }
        throw chainFailure;
    }

    @Nonnull
    private static JsonObject fetchWebEmbedded(
            @Nonnull final WebEmbeddedPlayer.EmbedAssets assets,
            @Nonnull final Downloader downloader,
            @Nonnull final Localization localization,
            @Nonnull final String videoId) throws IOException, ExtractionException {
        final JsonObject response = WebEmbeddedPlayer.postEmbeddedPlayer(assets, downloader,
                localization, videoId);
        WebEmbeddedPlayer.validateResponse(response, "Embedded player");
        WebEmbeddedPlayer.applyNsigRewrite(response, assets.playerJs, assets.jsUrl);
        return response;
    }

    @Nonnull
    static JsonObject fetchTvSamsung(
            @Nonnull final Downloader downloader,
            @Nonnull final Localization localization,
            @Nonnull final String videoId,
            @Nullable final WebEmbeddedPlayer.EmbedAssets assets)
            throws IOException, ExtractionException {
        final JsonObject client = new JsonObject();
        client.put("clientName", TV_SAMSUNG_CLIENT_NAME);
        client.put("clientVersion", TV_SAMSUNG_CLIENT_VERSION);
        client.put("deviceMake", TV_SAMSUNG_DEVICE_MAKE);
        client.put("deviceModel", TV_SAMSUNG_DEVICE_MODEL);
        client.put("userAgent", TV_SAMSUNG_USER_AGENT);
        client.put("osName", TV_SAMSUNG_OS_NAME);
        client.put("osVersion", TV_SAMSUNG_OS_VERSION);
        applyFixedClientFields(client, assets);

        final JsonObject response = postPlayerRequest(downloader, localization, videoId,
                client, WebEmbeddedPlayer.PLAYER_URL, TV_SAMSUNG_USER_AGENT,
                TV_SAMSUNG_CLIENT_NUMBER, TV_SAMSUNG_CLIENT_VERSION,
                WebEmbeddedPlayer.YOUTUBE_ORIGIN, assets, "tv_samsung");
        WebEmbeddedPlayer.validateResponse(response, "tv_samsung");
        if (assets != null) {
            WebEmbeddedPlayer.applyNsigRewrite(response, assets.playerJs, assets.jsUrl);
        }
        return response;
    }

    @Nonnull
    static JsonObject fetchVisionOs(
            @Nonnull final Downloader downloader,
            @Nonnull final Localization localization,
            @Nonnull final String videoId,
            @Nullable final WebEmbeddedPlayer.EmbedAssets assets)
            throws IOException, ExtractionException {
        final JsonObject client = new JsonObject();
        client.put("clientName", VISIONOS_CLIENT_NAME);
        client.put("clientVersion", VISIONOS_CLIENT_VERSION);
        client.put("deviceMake", VISIONOS_DEVICE_MAKE);
        client.put("deviceModel", VISIONOS_DEVICE_MODEL);
        client.put("userAgent", VISIONOS_USER_AGENT);
        client.put("osName", VISIONOS_OS_NAME);
        client.put("osVersion", VISIONOS_OS_VERSION);
        applyFixedClientFields(client, assets);

        final String url = VISIONOS_API_BASE + "player?prettyPrint=false";
        final JsonObject response = postPlayerRequest(downloader, localization, videoId,
                client, url, VISIONOS_USER_AGENT, VISIONOS_CLIENT_NUMBER,
                VISIONOS_CLIENT_VERSION, VISIONOS_ORIGIN, assets, "visionos");
        WebEmbeddedPlayer.validateResponse(response, "visionos");
        if (assets != null) {
            WebEmbeddedPlayer.applyNsigRewrite(response, assets.playerJs, assets.jsUrl);
        }
        return response;
    }

    private static void applyFixedClientFields(
            @Nonnull final JsonObject client,
            @Nullable final WebEmbeddedPlayer.EmbedAssets assets) {
        // yt-dlp _extract_context forces these guest-session fields for every client.
        client.put("hl", "en");
        client.put("timeZone", "UTC");
        client.put("utcOffsetMinutes", 0);
        if (assets != null && !assets.visitorData.isBlank()) {
            client.put("visitorData", assets.visitorData);
        }
    }

    @SuppressWarnings("checkstyle:ParameterNumber")
    @Nonnull
    private static JsonObject postPlayerRequest(
            @Nonnull final Downloader downloader,
            @Nonnull final Localization localization,
            @Nonnull final String videoId,
            @Nonnull final JsonObject client,
            @Nonnull final String url,
            @Nonnull final String userAgent,
            @Nonnull final String clientNumber,
            @Nonnull final String clientVersion,
            @Nonnull final String origin,
            @Nullable final WebEmbeddedPlayer.EmbedAssets assets,
            @Nonnull final String label)
            throws IOException, ExtractionException {
        final JsonObject context = new JsonObject();
        context.put("client", client);

        final JsonObject contentPlaybackContext = new JsonObject();
        contentPlaybackContext.put("html5Preference", "HTML5_PREF_WANTS");
        if (assets != null && assets.signatureTimestamp != null) {
            contentPlaybackContext.put("signatureTimestamp", assets.signatureTimestamp);
        }
        final JsonObject playbackContext = new JsonObject();
        playbackContext.put("contentPlaybackContext", contentPlaybackContext);

        final JsonObject body = new JsonObject();
        body.put("context", context);
        body.put("videoId", videoId);
        body.put("playbackContext", playbackContext);
        body.put("contentCheckOk", true);
        body.put("racyCheckOk", true);

        final Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("Content-Type", List.of("application/json"));
        headers.put("User-Agent", List.of(userAgent));
        headers.put("Accept", List.of("*/*"));
        headers.put("Accept-Language", List.of(WebEmbeddedPlayer.ACCEPT_LANGUAGE));
        headers.put("X-Youtube-Client-Name", List.of(clientNumber));
        headers.put("X-Youtube-Client-Version", List.of(clientVersion));
        headers.put("Origin", List.of(origin));
        if (assets != null && !assets.visitorData.isBlank()) {
            headers.put("X-Goog-Visitor-Id", List.of(assets.visitorData));
        }
        headers.put("Cookie", List.of(WebEmbeddedPlayer.withSocsCookie(
                assets == null ? null : assets.cookies)));

        final byte[] bodyBytes = JsonWriter.string(body).getBytes(StandardCharsets.UTF_8);
        final Response response = WebEmbeddedPlayer.executePost(downloader, url, headers,
                bodyBytes, localization);
        WebEmbeddedPlayer.ensureSuccessful(response, "YouTube " + label + " player response");
        return WebEmbeddedPlayer.parseJsonResponse(response, label + " player");
    }

    @Nonnull
    private static ExtractionException clientFailure(@Nonnull final String client,
                                                     @Nonnull final Exception e) {
        return new ExtractionException(client + " fallback failed: " + e.getMessage(), e);
    }
}
