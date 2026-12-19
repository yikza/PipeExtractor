/*
 * SPDX-FileCopyrightText: 2026 eytb contributors
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.extractor.services.youtube;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;

/**
 * Process-wide hook for the yt-dlp-ejs JavaScript evaluator used to solve YouTube's {@code n}
 * (nsig) parameter.
 *
 * <p>When no evaluator is installed, the web_embedded fallback returns stream URLs unchanged,
 * which preserves the previous behaviour. Install an evaluator with
 * {@link #setEvaluator(JsEvaluator)} to enable solving.</p>
 */
public final class YoutubeEjs {

    @Nullable
    private static volatile JsEvaluator evaluator;

    @Nullable
    private static volatile YoutubeNsigSolver solver;

    private YoutubeEjs() {
    }

    /**
     * Installs the evaluator used for {@code n} signature solving, or clears it when
     * {@code null} is passed.
     *
     * @param newEvaluator the evaluator, or {@code null} to disable solving
     */
    public static void setEvaluator(@Nullable final JsEvaluator newEvaluator) {
        synchronized (YoutubeEjs.class) {
            evaluator = newEvaluator;
            solver = null;
        }
    }

    /**
     * Returns the currently installed evaluator.
     *
     * @return the evaluator, or {@code null} if none is installed
     */
    @Nullable
    public static JsEvaluator getEvaluator() {
        return evaluator;
    }

    /**
     * Returns the shared solver for the given evaluator, creating it (or recreating it after
     * the evaluator changed) as needed.
     *
     * @param currentEvaluator the evaluator to solve with
     * @return a solver bound to {@code currentEvaluator}
     */
    @Nonnull
    static synchronized YoutubeNsigSolver solverFor(final JsEvaluator currentEvaluator) {
        final YoutubeNsigSolver existing = solver;
        if (existing == null || evaluator != currentEvaluator) {
            final YoutubeNsigSolver fresh = new YoutubeNsigSolver(currentEvaluator);
            solver = fresh;
            return fresh;
        }
        return existing;
    }
}
