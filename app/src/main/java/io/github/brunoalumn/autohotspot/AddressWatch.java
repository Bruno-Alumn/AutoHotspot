// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

/**
 * Says what a change of network means for being found by the user's other phones. Android reports
 * many changes that leave this phone's addresses as they were, and those should cost nothing.
 * Pure, so it is unit-tested.
 */
final class AddressWatch {
    enum Step {
        NOTHING,
        /** A network was joined with the address this phone had before: others may have moved. */
        SEARCH,
        /** Only the Tailscale address is new, which nothing on the Wi-Fi needs to hear about. */
        ANNOUNCE,
        /** The address on the Wi-Fi is new: advertise again, search, and tell the other phones. */
        READVERTISE
    }

    /** The last address of each kind. Losing a network doesn't make its address new on return. */
    private String lanIp = "";
    private String tailscaleIp = "";
    private boolean started;

    /**
     * {@code joined} when a network appeared since the last call. The first call only notes where
     * this phone starts out, which the other phones learned when they synced.
     */
    synchronized Step next(WifiPeerStore.Addresses now, boolean joined) {
        String lan = now == null || now.lanIp == null ? "" : now.lanIp;
        String tailscale = now == null || now.tailscaleIp == null ? "" : now.tailscaleIp;
        boolean lanMoved = !lan.isEmpty() && !lan.equals(lanIp);
        boolean tailscaleMoved = !tailscale.isEmpty() && !tailscale.equals(tailscaleIp);
        if (!lan.isEmpty()) lanIp = lan;
        if (!tailscale.isEmpty()) tailscaleIp = tailscale;
        boolean first = !started;
        started = true;
        if (!first && lanMoved) return Step.READVERTISE;
        if (!first && tailscaleMoved) return Step.ANNOUNCE;
        return joined ? Step.SEARCH : Step.NOTHING;
    }
}
