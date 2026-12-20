package org.schabi.newpipe.extractor.services.youtube;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.Test;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.util.List;

public class YoutubeStreamExtractorFallbackTest implements InitYoutubeTest {

    private static final String VIDEO_ID = "j6F-bXTR2K0";
    private static final String WATCH_URL = "https://www.youtube.com/watch?v=" + VIDEO_ID;

    private boolean isLive(StreamInfo info) {
        return StreamType.LIVE_STREAM.equals(info.getStreamType());
    }

    private String getLive(StreamInfo info) {
        if (!info.getHlsUrl().isEmpty()) {
            return info.getHlsUrl();
        } else if (!info.getDashMpdUrl().isEmpty()) {
            return info.getDashMpdUrl();
        } else {
            return "";
        }
    }

    @Test
    void test() throws Exception {
        final StreamInfo streamInfo = StreamInfo.getInfo(ServiceList.YouTube, WATCH_URL);
        if (isLive(streamInfo)) {
            assertFalse(getLive(streamInfo).isEmpty());
            return;
        }
        final List<VideoStream> videoStreams = streamInfo.getVideoStreams();
        assertFalse(videoStreams.isEmpty());
    }
}
