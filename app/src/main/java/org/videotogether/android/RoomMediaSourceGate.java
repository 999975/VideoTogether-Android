package org.videotogether.android;

/**
 * Confirms a changed room media URL across multiple spaced room snapshots.
 *
 * VideoTogether browser hosts can report a transient video element while a
 * page contains multiple players. A member should not replace an already
 * loaded item after a single changed URL.
 */
final class RoomMediaSourceGate {
    static final int REQUIRED_CONSECUTIVE_UPDATES = 3;
    static final long MIN_UPDATE_INTERVAL_MS = 750L;
    static final long MAX_UPDATE_GAP_MS = 5000L;

    private String candidateUrl = "";
    private int consecutiveUpdates = 0;
    private long lastCountedAtMs = 0L;

    /**
     * Returns true when the incoming URL is the current URL or has been
     * observed consistently enough to become the new media item.
     */
    boolean shouldApply(String incomingUrl, String currentUrl, long nowMs) {
        if (incomingUrl == null || incomingUrl.isEmpty()) {
            reset();
            return false;
        }
        if (incomingUrl.equals(currentUrl)) {
            reset();
            return true;
        }

        if (!incomingUrl.equals(candidateUrl)
                || consecutiveUpdates == 0
                || nowMs < lastCountedAtMs
                || nowMs - lastCountedAtMs > MAX_UPDATE_GAP_MS) {
            candidateUrl = incomingUrl;
            consecutiveUpdates = 1;
            lastCountedAtMs = nowMs;
            return false;
        }

        if (nowMs - lastCountedAtMs >= MIN_UPDATE_INTERVAL_MS) {
            consecutiveUpdates++;
            lastCountedAtMs = nowMs;
        }

        if (consecutiveUpdates >= REQUIRED_CONSECUTIVE_UPDATES) {
            reset();
            return true;
        }
        return false;
    }

    String getCandidateUrl() {
        return candidateUrl;
    }

    int getConsecutiveUpdates() {
        return consecutiveUpdates;
    }

    void reset() {
        candidateUrl = "";
        consecutiveUpdates = 0;
        lastCountedAtMs = 0L;
    }
}
