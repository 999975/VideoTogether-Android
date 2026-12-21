package org.videotogether.android;

/**
 * Tracks default-network handovers without depending on Android framework classes.
 * Calls are made from the main-thread callbacks in MainActivity.
 */
final class PlaybackNetworkState {
    private Object currentNetwork;
    private boolean waitingForNetwork;

    boolean onLost(Object network) {
        if (currentNetwork != null && !currentNetwork.equals(network)) return false;
        currentNetwork = null;
        waitingForNetwork = true;
        return true;
    }

    boolean onAvailable(Object network) {
        currentNetwork = network;
        return waitingForNetwork;
    }

    boolean onValidated(Object network) {
        if (currentNetwork == null || !currentNetwork.equals(network) || !waitingForNetwork) {
            return false;
        }
        waitingForNetwork = false;
        return true;
    }

    boolean isWaitingForNetwork() {
        return waitingForNetwork;
    }

    void reset() {
        currentNetwork = null;
        waitingForNetwork = false;
    }
}
