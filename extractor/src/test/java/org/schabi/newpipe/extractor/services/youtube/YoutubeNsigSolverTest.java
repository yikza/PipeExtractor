package org.schabi.newpipe.extractor.services.youtube;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.schabi.newpipe.extractor.services.youtube.YoutubeNsigSolver.resource;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

class YoutubeNsigSolverTest {

    @Test
    void test() throws Exception {
        String playerJs = resource("player.js");

        final Map<String, String> map =
                new YoutubeNsigSolver(null).solve(playerJs, List.of("RAW_N"));

        assertTrue(map.containsKey("RAW_N"));
    }
}
