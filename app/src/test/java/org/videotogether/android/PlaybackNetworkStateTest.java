package org.videotogether.android;

import org.junit.Test;

import static org.junit.Assert.*;

public class PlaybackNetworkStateTest {
    @Test public void ignoresDelayedLossFromPreviousDefaultNetwork() {
        PlaybackNetworkState state = new PlaybackNetworkState();
        String wifi = new String("wifi");
        String mobile = new String("mobile");

        assertFalse(state.onAvailable(wifi));
        assertTrue(state.onLost(wifi));
        assertTrue(state.onAvailable(mobile));
        assertFalse(state.onLost(wifi));
        assertTrue(state.isWaitingForNetwork());
        assertTrue(state.onValidated(mobile));
        assertFalse(state.isWaitingForNetwork());
    }

    @Test public void onlyCurrentValidatedNetworkResumesPendingPlayback() {
        PlaybackNetworkState state = new PlaybackNetworkState();
        state.onAvailable("wifi");
        assertTrue(state.onLost("wifi"));
        state.onAvailable("mobile");

        assertFalse(state.onValidated("wifi"));
        assertTrue(state.isWaitingForNetwork());
        assertTrue(state.onValidated("mobile"));
        assertFalse(state.isWaitingForNetwork());
    }

    @Test public void availableNetworkDoesNotClearWaitingUntilValidated() {
        PlaybackNetworkState state = new PlaybackNetworkState();
        state.onAvailable("wifi");
        state.onLost("wifi");

        assertTrue(state.onAvailable("mobile"));
        assertTrue(state.isWaitingForNetwork());
        assertFalse(state.onValidated("another-network"));
        assertTrue(state.isWaitingForNetwork());
        assertTrue(state.onValidated("mobile"));
        assertFalse(state.isWaitingForNetwork());
    }

    @Test public void resetClearsNetworkAndWaitingState() {
        PlaybackNetworkState state = new PlaybackNetworkState();
        state.onAvailable("wifi");
        state.onLost("wifi");

        state.reset();

        assertFalse(state.isWaitingForNetwork());
        assertFalse(state.onValidated("wifi"));
        assertFalse(state.onLost("wifi"));
    }
}
