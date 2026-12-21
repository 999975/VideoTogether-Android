package org.videotogether.android;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class HlsPlaylistUriResolverTest {
    private static final String CDN = "https://cdn.example.net/live/channel/index.m3u8";

    @Test public void resolvesChildPlaylistRelativeToEffectiveRedirectUrl() {
        assertEquals("https://cdn.example.net/live/channel/variant/720p.m3u8",
                HlsPlaylistUriResolver.resolvePlaylistUris("variant/720p.m3u8", CDN));
    }

    @Test public void resolvesSegmentRelativeToEffectiveRedirectUrl() {
        assertEquals("#EXTM3U\nhttps://cdn.example.net/live/channel/segment001.ts\n",
                HlsPlaylistUriResolver.resolvePlaylistUris("#EXTM3U\nsegment001.ts\n", CDN));
    }

    @Test public void resolvesKeyAndMapUriAttributes() {
        String playlist = "#EXT-X-KEY:METHOD=AES-128,URI=\"../keys/key.bin\"\n"
                + "#EXT-X-MAP:URI=\"init.mp4\"\n";
        String expected = "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example.net/live/keys/key.bin\"\n"
                + "#EXT-X-MAP:URI=\"https://cdn.example.net/live/channel/init.mp4\"\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolveUriAttributes(playlist, CDN));
    }

    @Test public void leavesAbsoluteUrisUnchanged() {
        String absolute = "https://media.example.org/video/segment.ts";
        assertEquals(absolute, HlsPlaylistUriResolver.resolvePlaylistUris(absolute, CDN));
        assertEquals("#EXT-X-KEY:METHOD=AES-128,URI=\"" + absolute + "\"",
                HlsPlaylistUriResolver.resolveUriAttributes(
                        "#EXT-X-KEY:METHOD=AES-128,URI=\"" + absolute + "\"", CDN));
    }

    @Test public void preservesCommentsAndCrLfLineEndings() {
        String input = "#EXTM3U\r\n#EXT-X-VERSION:3\r\n  segment.ts  \r\n";
        String expected = "#EXTM3U\r\n#EXT-X-VERSION:3\r\n  https://cdn.example.net/live/channel/segment.ts  \r\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolvePlaylistUris(input, CDN));
    }

    @Test public void preservesLfLineEndings() {
        String input = "#EXTM3U\nsegment.ts\n";
        String expected = "#EXTM3U\nhttps://cdn.example.net/live/channel/segment.ts\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolvePlaylistUris(input, CDN));
    }

    @Test public void rewritesOnlyTheUriAttributeName() {
        String input = "#EXT-X-EXAMPLE:NOTURI=\"relative/keep.bin\",URI=\"relative/key.bin\"\n";
        String expected = "#EXT-X-EXAMPLE:NOTURI=\"relative/keep.bin\",URI=\"https://cdn.example.net/live/channel/relative/key.bin\"\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolveUriAttributes(input, CDN));
    }

    @Test public void resolvesMediaAndIFramePlaylistUriAttributes() {
        String playlist = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",URI=\"audio/en.m3u8\"\n"
                + "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=128000,URI=\"iframes/low.m3u8\"\n";
        String expected = "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"audio\",NAME=\"English\",URI=\"https://cdn.example.net/live/channel/audio/en.m3u8\"\n"
                + "#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=128000,URI=\"https://cdn.example.net/live/channel/iframes/low.m3u8\"\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolveUriAttributes(playlist, CDN));
    }

    @Test public void preservesMalformedUriAttributeValues() {
        String playlist = "#EXT-X-KEY:METHOD=AES-128,URI=\"http://[invalid\"\n";
        assertEquals(playlist, HlsPlaylistUriResolver.resolveUriAttributes(playlist, CDN));
    }

    @Test public void preservesContentWhenBaseUrlIsInvalid() {
        String playlist = "#EXT-X-MAP:URI=\"init.mp4\"";
        assertEquals(playlist, HlsPlaylistUriResolver.resolveUriAttributes(playlist, "https://[invalid"));
        assertEquals(playlist, HlsPlaylistUriResolver.resolvePlaylistUris(playlist, "https://[invalid"));
    }

    @Test public void resolvesQueryOnlyAndProtocolRelativeUris() {
        String playlist = "#EXT-X-KEY:METHOD=AES-128,URI=\"?token=abc\"\n"
                + "#EXT-X-MAP:URI=\"//media.example.org/init.mp4\"\n";
        String expected = "#EXT-X-KEY:METHOD=AES-128,URI=\"https://cdn.example.net/live/channel/index.m3u8?token=abc\"\n"
                + "#EXT-X-MAP:URI=\"https://media.example.org/init.mp4\"\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolveUriAttributes(playlist, CDN));
    }

    @Test public void resolvesQueryOnlyAndFragmentOnlyPlaylistLines() {
        String input = "?token=abc\\n#fragment\\n";
        String expected = "https://cdn.example.net/live/channel/index.m3u8?token=abc\\n"
                + "https://cdn.example.net/live/channel/index.m3u8?token=old#fragment\\n";
        String baseWithQuery = "https://cdn.example.net/live/channel/index.m3u8?token=old";
        assertEquals(expected, HlsPlaylistUriResolver.resolvePlaylistUris(input, baseWithQuery));
    }

    @Test public void resolvesProtocolRelativePlaylistLines() {
        assertEquals("https://media.example.org/segment.ts\\n",
                HlsPlaylistUriResolver.resolvePlaylistUris("//media.example.org/segment.ts\\n", CDN));
    }

    @Test public void acceptsWhitespaceAndCaseInUriAttributeName() {
        String playlist = "#EXT-X-MAP:uri = \"init.mp4\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO, URI = \"audio/en.m3u8\"\n";
        String expected = "#EXT-X-MAP:uri = \"https://cdn.example.net/live/channel/init.mp4\"\n"
                + "#EXT-X-MEDIA:TYPE=AUDIO, URI = \"https://cdn.example.net/live/channel/audio/en.m3u8\"\n";
        assertEquals(expected, HlsPlaylistUriResolver.resolveUriAttributes(playlist, CDN));
    }

    @Test public void usesEffectiveRedirectUrlAsBaseForTagAttributes() {
        String effective = "https://edge.example.com/a/b/master.m3u8";
        assertEquals("#EXT-X-MAP:URI=\"https://edge.example.com/a/b/init.mp4\"",
                HlsPlaylistUriResolver.resolveUriAttributes("#EXT-X-MAP:URI=\"init.mp4\"", effective));
    }
}
