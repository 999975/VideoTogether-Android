package org.videotogether.android;

import org.junit.Test;

import static org.junit.Assert.*;

public class RoomMediaSourceGateTest {
    @Test public void requiresThreeConsistentRoomUpdatesBeforeSwitching() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/episode-b.m3u8",
                "https://example.com/episode-a.m3u8", 1000L));
        assertFalse(gate.shouldApply("https://example.com/episode-b.m3u8",
                "https://example.com/episode-a.m3u8", 3000L));
        assertTrue(gate.shouldApply("https://example.com/episode-b.m3u8",
                "https://example.com/episode-a.m3u8", 5000L));
        assertEquals("", gate.getCandidateUrl());
        assertEquals(0, gate.getConsecutiveUpdates());
    }

    @Test public void alternatingUrlsNeverConfirmASwitch() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1000L));
        assertFalse(gate.shouldApply("https://example.com/c.m3u8", "https://example.com/a.m3u8", 3000L));
        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 5000L));
        assertEquals(1, gate.getConsecutiveUpdates());
    }

    @Test public void returningToCurrentUrlCancelsPendingSwitch() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1000L));
        assertTrue(gate.shouldApply("https://example.com/a.m3u8", "https://example.com/a.m3u8", 3000L));
        assertEquals("", gate.getCandidateUrl());
        assertEquals(0, gate.getConsecutiveUpdates());
    }

    @Test public void candidateExpiresAfterLongGap() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1000L));
        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 7000L));
        assertEquals(1, gate.getConsecutiveUpdates());
    }

    @Test public void rapidDuplicateSnapshotsDoNotCountAsSeparateUpdates() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1000L));
        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1100L));
        assertEquals(1, gate.getConsecutiveUpdates());
    }

    @Test public void emptyUrlAndExplicitResetClearCandidate() {
        RoomMediaSourceGate gate = new RoomMediaSourceGate();

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 1000L));
        assertFalse(gate.shouldApply("", "https://example.com/a.m3u8", 3000L));
        assertEquals("", gate.getCandidateUrl());

        assertFalse(gate.shouldApply("https://example.com/b.m3u8", "https://example.com/a.m3u8", 5000L));
        gate.reset();
        assertEquals("", gate.getCandidateUrl());
    }
}
