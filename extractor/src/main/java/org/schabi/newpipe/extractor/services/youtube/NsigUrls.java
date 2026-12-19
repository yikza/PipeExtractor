/*
 * SPDX-FileCopyrightText: 2026 eytb contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nonnull;

/**
 * Text helpers for YouTube's {@code n} (nsig) URL parameter, ported from eytb's
 * {@code NsigUrls}.
 *
 * <p>Stream URLs carry {@code n} in two shapes: as a query parameter
 * ({@code ...?n=VALUE&...}) and as a path segment ({@code .../n/VALUE/...}). If the value is
 * not replaced with the solved one, googlevideo responds with HTTP 403; this class only does
 * the text mapping, solving lives in {@link YoutubeNsigSolver}.</p>
 */
public final class NsigUrls {

    private static final Pattern N_PATH = Pattern.compile("/n/([^/]+)/");

    private NsigUrls() {
    }

    /**
     * Extracts all {@code n} values from a URL (query parameter and path segment forms),
     * preserving duplicates.
     *
     * @param url the URL to inspect
     * @return the {@code n} values found in the URL, in order of appearance
     */
    @Nonnull
    public static List<String> values(@Nonnull final String url) {
        final List<String> out = new ArrayList<>();
        final int queryAt = url.indexOf('?');
        if (queryAt >= 0) {
            String query = url.substring(queryAt + 1);
            final int hashAt = query.indexOf('#');
            if (hashAt >= 0) {
                query = query.substring(0, hashAt);
            }
            for (final String part : query.split("&", -1)) {
                if (part.startsWith("n=") && part.length() > 2) {
                    out.add(part.substring(2));
                }
            }
        }
        final String path = queryAt >= 0 ? url.substring(0, queryAt) : url;
        final Matcher matcher = N_PATH.matcher(path);
        while (matcher.find()) {
            final String value = matcher.group(1);
            if (!value.isBlank()) {
                out.add(value);
            }
        }
        return out;
    }

    /**
     * Replaces known {@code n} values in a URL using the supplied raw-to-solved mapping.
     * Unknown values are left untouched.
     *
     * @param url  the URL to rewrite
     * @param nsig map from raw {@code n} value to solved value
     * @return the rewritten URL
     */
    @Nonnull
    public static String rewrite(@Nonnull final String url,
                                 @Nonnull final Map<String, String> nsig) {
        if (nsig.isEmpty()) {
            return url;
        }
        final int queryAt = url.indexOf('?');
        final String rawBase = queryAt >= 0 ? url.substring(0, queryAt) : url;
        final Matcher matcher = N_PATH.matcher(rawBase);
        final StringBuffer base = new StringBuffer();
        while (matcher.find()) {
            final String solved = nsig.get(matcher.group(1));
            final String replacement = solved != null ? "/n/" + solved + "/" : matcher.group();
            matcher.appendReplacement(base, Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(base);
        if (queryAt < 0) {
            return base.toString();
        }

        final String[] parts = url.substring(queryAt + 1).split("&", -1);
        final List<String> rewritten = new ArrayList<>(parts.length);
        for (final String part : parts) {
            if (part.startsWith("n=") && part.length() > 2) {
                final String solved = nsig.get(part.substring(2));
                rewritten.add(solved != null ? "n=" + solved : part);
            } else {
                rewritten.add(part);
            }
        }
        return base + "?" + String.join("&", rewritten);
    }

    /**
     * Replaces known {@code n} values in every non-comment line of an HLS playlist.
     *
     * @param text the playlist text
     * @param nsig map from raw {@code n} value to solved value
     * @return the rewritten playlist text
     */
    @Nonnull
    public static String rewritePlaylist(@Nonnull final String text,
                                         @Nonnull final Map<String, String> nsig) {
        if (nsig.isEmpty() || (!text.contains("/n/") && !text.contains("n="))) {
            return text;
        }
        final String[] lines = text.split("\n", -1);
        final StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                out.append('\n');
            }
            String line = lines[i];
            final boolean cr = line.endsWith("\r");
            if (cr) {
                line = line.substring(0, line.length() - 1);
            }
            final String fixed;
            if (line.isBlank() || line.startsWith("#")) {
                fixed = line;
            } else {
                fixed = rewrite(line, nsig);
            }
            out.append(fixed);
            if (cr) {
                out.append('\r');
            }
        }
        return out.toString();
    }
}
