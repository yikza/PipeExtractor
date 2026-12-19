/*
 * SPDX-FileCopyrightText: 2026 eytb contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import com.grack.nanojson.JsonArray;
import com.grack.nanojson.JsonObject;
import com.grack.nanojson.JsonParser;
import com.grack.nanojson.JsonParserException;
import com.grack.nanojson.JsonWriter;

import org.schabi.newpipe.extractor.utils.JavaScript;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Solver for YouTube's {@code n} (nsig) URL parameter, ported from eytb's
 * {@code YoutubeNsigSolver}.
 *
 * <p>Stream URLs returned by the {@code web_embedded} client carry an {@code n} parameter
 * which must be transformed by a function inside the player JavaScript; using the raw value
 * (or removing it) results in HTTP 403 from googlevideo. NewPipeExtractor's Rhino based
 * deobfuscator currently fails on recent player scripts, so this class speaks the
 * yt-dlp-ejs protocol instead: the bundled {@code yt.solver.lib.min.js} and
 * {@code yt.solver.core.min.js} are combined with a small {@code require}/
 * {@code structuredClone} shim, and {@code jsc.default({...})} is evaluated through a
 * {@link JsEvaluator}.</p>
 *
 * <p>The first call for a player sends the full player script with
 * {@code output_preprocessed: true} and caches the returned {@code preprocessed_player};
 * later calls send {@code type: "preprocessed"} so the player does not have to be parsed
 * again. Solved {@code n} values are cached per player fingerprint as well; changing the
 * player clears both caches. If the preprocessed blob is rejected, the solver retries once
 * with the full player script.</p>
 */
public final class YoutubeNsigSolver {

    private static final String RESOURCE_PATH =
            "/org/schabi/newpipe/extractor/services/youtube/ejs/";

    /**
     * Matches yt-dlp's player cache key parts: {@code /s/player/<id>/<variant>.vflset/...}.
     */
    private static final Pattern PLAYER_URL_PATTERN =
            Pattern.compile("/s/player/([^/?#]+)/([^/?#]+?)\\.vflset(?:/|$)");

    /**
     * Matches the patches from yt-dlp-ejs' {@code _construct_stdin}: {@code require} reads
     * from the {@code lib} global and {@code structuredClone} is polyfilled when missing.
     */
    private static final String SHIM =
            "function require(name) {\n"
                    + "  const result = (lib?.lib ?? lib)[name];\n"
                    + "  if (!result) { throw `Missing library: ${name}`; }\n"
                    + "  return result;\n"
                    + "}\n"
                    + "if (typeof structuredClone !== \"function\") {\n"
                    + "  globalThis.structuredClone = function(x) {"
                    + " return JSON.parse(JSON.stringify(x)); };\n"
                    + "}\n";

    private final JsEvaluator js;

    /** Player JS fingerprint; the caches are reset when this changes. */
    @Nullable
    private String playerKey;

    /** yt-dlp-ejs {@code preprocessed_player} output for the current player, if any. */
    @Nullable
    private String preprocessed;

    /** Solved {@code n} values for the current player (raw to solved). */
    private final Map<String, String> solved = new LinkedHashMap<>();

    /**
     * Creates a solver that runs the yt-dlp-ejs scripts through the given evaluator.
     *
     * @param evaluator the JavaScript evaluator
     */
    public YoutubeNsigSolver(final JsEvaluator evaluator) {
        this.js = evaluator;
    }

    /**
     * Solves the given {@code n} challenges against the supplied player script.
     *
     * <p>Returns only the requested challenges that could be solved; on failure (no
     * evaluator result, malformed output, unexpected shape) the map is empty or partial
     * and no made-up values are returned.</p>
     *
     * @param playerJs   the player JavaScript source
     * @param challenges raw {@code n} values extracted from stream URLs
     * @return a map from raw {@code n} value to solved value for the requested challenges
     */
    @Nonnull
    public Map<String, String> solve(@Nullable final String playerJs,
                                     @Nonnull final List<String> challenges) {
        return solve(playerJs, null, challenges);
    }

    /**
     * Solves the given {@code n} challenges against the supplied player script, using
     * {@code playerKey} (usually {@link #playerCacheKey(String)} of the player JS URL) as the
     * cache key for the raw/preprocessed player state.
     *
     * <p>When {@code playerKey} is {@code null} or blank, a content fingerprint of
     * {@code playerJs} is used instead, preserving the old behaviour.</p>
     *
     * @param playerJs   the player JavaScript source
     * @param playerKeyHint cache key derived from the player URL (may be {@code null})
     * @param challenges raw {@code n} values extracted from stream URLs
     * @return a map from raw {@code n} value to solved value for the requested challenges
     */
    @Nonnull
    public synchronized Map<String, String> solve(@Nullable final String playerJs,
                                                  @Nullable final String playerKeyHint,
                                                  @Nonnull final List<String> challenges) {
        if (challenges.isEmpty() || playerJs == null || playerJs.isBlank()) {
            return new LinkedHashMap<>();
        }
        resetIfPlayerChanged(playerJs, playerKeyHint);

        final List<String> missing = new ArrayList<>();
        for (final String challenge : challenges) {
            // Skip values which are already solved (either a known raw challenge or a value
            // produced by a previous solve). This mirrors eytb's covered() guard: rewriting a
            // solved n value a second time breaks the URL and yields HTTP 403.
            if (!solved.containsKey(challenge) && !solved.containsValue(challenge)
                    && !missing.contains(challenge)) {
                missing.add(challenge);
            }
        }
        if (!missing.isEmpty()) {
            solveMissing(playerJs, missing);
        }

        final Map<String, String> wanted = new LinkedHashMap<>();
        for (final String raw : challenges) {
            final String value = solved.get(raw);
            if (value != null) {
                wanted.put(raw, value);
            }
        }
        return wanted;
    }

    private void resetIfPlayerChanged(@Nonnull final String playerJs,
                                      @Nullable final String playerKeyHint) {
        final String key = playerKeyHint != null && !playerKeyHint.isBlank()
                ? playerKeyHint
                : fingerprintOf(playerJs);
        if (!key.equals(playerKey)) {
            playerKey = key;
            preprocessed = null;
            solved.clear();
        }
    }

    /**
     * Derives yt-dlp's {@code <playerId>-<variant>} cache key from a player JS URL such as
     * {@code https://www.youtube.com/s/player/<id>/<name>.vflset/en_US/base.js}. URLs which do
     * not match that shape are returned unchanged (full URL fallback).
     *
     * @param playerUrl the player JS URL, or {@code null}
     * @return the cache key, or {@code null} when no URL was supplied
     */
    @Nullable
    static String playerCacheKey(@Nullable final String playerUrl) {
        if (playerUrl == null || playerUrl.isBlank()) {
            return null;
        }
        final Matcher matcher = PLAYER_URL_PATTERN.matcher(playerUrl);
        if (matcher.find()) {
            return matcher.group(1) + "-" + matcher.group(2);
        }
        return playerUrl;
    }

    /**
     * Solves the missing challenges, trying the cached preprocessed player first and falling
     * back to the full player script once if the cache is stale or broken.
     */
    private boolean solveMissing(@Nonnull final String playerJs,
                                 @Nonnull final List<String> missing) {
        final String cached = preprocessed;
        if (cached != null) {
            final String output = runScript(missing, cached, null);
            if (output != null) {
                collect(output);
                if (allSolved(missing)) {
                    return true;
                }
            }
            preprocessed = null;
        }
        final String output = runScript(missing, null, playerJs);
        if (output == null) {
            return false;
        }
        collect(output);
        return allSolved(missing);
    }

    private boolean allSolved(@Nonnull final List<String> missing) {
        for (final String raw : missing) {
            if (!solved.containsKey(raw)) {
                return false;
            }
        }
        return true;
    }

    @Nullable
    private String runScript(@Nonnull final List<String> missing,
                             @Nullable final String preprocessedPlayer,
                             @Nullable final String playerJs) {
        final String lib = resource("yt.solver.lib.min.js");
        final String core = resource("yt.solver.core.min.js");
        if (lib == null || core == null) {
            return null;
        }

        final StringBuilder requests = new StringBuilder();
        for (final String challenge : missing) {
            if (requests.length() > 0) {
                requests.append(',');
            }
            requests.append("{\"type\":\"n\",\"challenges\":[")
                    .append(JsonWriter.string(challenge))
                    .append("]}");
        }

        final String data;
        if (preprocessedPlayer != null) {
            data = "{\"type\":\"preprocessed\",\"preprocessed_player\":"
                    + JsonWriter.string(preprocessedPlayer)
                    + ",\"requests\":[" + requests + "]}";
        } else {
            data = "{\"type\":\"player\",\"player\":"
                    + JsonWriter.string(playerJs == null ? "" : playerJs)
                    + ",\"requests\":[" + requests + "],\"output_preprocessed\":true}";
        }

        final String script = lib + "\n" + SHIM + "\n" + core
                + "\nJSON.stringify(jsc.default(" + data + "));";
        try {
            if (js != null) return js.evaluate(script, "yt-solver");
            return JavaScript.evaluate(script, "yt-solver");
        } catch (final Exception e) {
            return null;
        }
    }

    /**
     * Processes the solver output: records all {@code responses[].data} entries in
     * {@link #solved} and stores {@code preprocessed_player} when present. Output shape:
     * {@code {"type":"result","responses":[{"type":"result","data":{"n":"n2"}}],
     * "preprocessed_player":"..."}}.
     */
    private void collect(@Nonnull final String output) {
        final JsonObject obj;
        try {
            obj = JsonParser.object().from(output);
        } catch (final JsonParserException e) {
            return;
        }
        if (obj == null) {
            return;
        }

        final JsonArray responses = obj.getArray("responses");
        if (responses != null) {
            for (int i = 0; i < responses.size(); i++) {
                final Object item = responses.get(i);
                if (!(item instanceof JsonObject)) {
                    continue;
                }
                final JsonObject data = ((JsonObject) item).getObject("data");
                if (data == null) {
                    continue;
                }
                for (final String key : data.keySet()) {
                    final String value = data.getString(key);
                    if (value != null && !value.isBlank()) {
                        solved.put(key, value);
                    }
                }
            }
        }

        final String fresh = obj.getString("preprocessed_player");
        if (preprocessed == null && fresh != null && !fresh.isBlank()) {
            preprocessed = fresh;
        }
    }

    @Nonnull
    private static String fingerprintOf(@Nonnull final String playerJs) {
        try {
            final MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(playerJs.getBytes(StandardCharsets.UTF_8)));
        } catch (final NoSuchAlgorithmException e) {
            return Integer.toHexString(playerJs.hashCode());
        }
    }

    @Nullable
    private static String resource(@Nonnull final String name) {
        try (InputStream in = YoutubeNsigSolver.class.getResourceAsStream(RESOURCE_PATH + name)) {
            if (in == null) {
                return null;
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            return null;
        }
    }
}