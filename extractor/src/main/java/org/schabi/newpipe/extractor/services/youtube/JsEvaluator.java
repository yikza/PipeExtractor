/*
 * SPDX-FileCopyrightText: 2026 eytb contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Abstraction over a JavaScript engine capable of running the yt-dlp-ejs solver scripts.
 *
 * <p>The extractor itself does not ship a JavaScript engine. Applications install an
 * implementation (for example one backed by Android WebView) through
 * {@link YoutubeEjs#setEvaluator(JsEvaluator)} so that {@link YoutubeNsigSolver} can solve
 * YouTube's {@code n} (nsig) parameter.</p>
 */
@FunctionalInterface
public interface JsEvaluator {

    /**
     * Evaluates a script and returns the string result of its last expression.
     *
     * @param script   the JavaScript source to evaluate
     * @param filename a logical filename passed to the engine for diagnostics
     * @return the string result, or {@code null} if the engine produced no result
     * @throws Exception if the engine fails to evaluate the script
     */
    @Nullable
    String evaluate(@Nonnull String script, @Nonnull String filename) throws Exception;
}
