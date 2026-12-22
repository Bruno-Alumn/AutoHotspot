// SPDX-License-Identifier: GPL-3.0-only
package io.github.brunoalumn.autohotspot;

import static org.junit.Assert.assertEquals;

import io.github.brunoalumn.autohotspot.AddressWatch.Step;
import io.github.brunoalumn.autohotspot.WifiPeerStore.Addresses;
import org.junit.Test;

public final class AddressWatchTest {
    private static final String TAILSCALE = "100.101.1.1";
    private static final String HOME = "192.168.1.20";

    private final AddressWatch watch = new AddressWatch();

    private static Addresses at(String tailscale, String lan) {
        return new Addresses(tailscale, lan);
    }

    @Test
    public void whereThePhoneStartsOutIsNotNews() {
        assertEquals(Step.NOTHING, watch.next(at(TAILSCALE, HOME), false));
        // Android reports every network once when the service starts listening.
        assertEquals(Step.SEARCH, watch.next(at(TAILSCALE, HOME), true));
    }

    @Test
    public void aFirstLookOnJoiningOnlySearches() {
        assertEquals(Step.SEARCH, watch.next(at(TAILSCALE, HOME), true));
    }

    @Test
    public void changesThatLeaveTheAddressesAloneCostNothing() {
        watch.next(at(TAILSCALE, HOME), false);
        for (int i = 0; i < 5; i++) {
            assertEquals(Step.NOTHING, watch.next(at(TAILSCALE, HOME), false));
        }
    }

    @Test
    public void aNewAddressFromTheRouterIsAdvertisedAgain() {
        watch.next(at(TAILSCALE, HOME), false);
        assertEquals(Step.READVERTISE, watch.next(at(TAILSCALE, "192.168.1.77"), false));
        // Once per change.
        assertEquals(Step.NOTHING, watch.next(at(TAILSCALE, "192.168.1.77"), false));
    }

    @Test
    public void anotherWifiIsAdvertisedOnToo() {
        watch.next(at("", HOME), false);
        assertEquals(Step.READVERTISE, watch.next(at("", "10.0.0.8"), true));
        assertEquals(Step.READVERTISE, watch.next(at("", HOME), true));
    }

    @Test
    public void onlyANewTailscaleAddressIsToldToThePhonesAndNotTheWifi() {
        watch.next(at(TAILSCALE, HOME), false);
        assertEquals(Step.ANNOUNCE, watch.next(at("100.101.9.9", HOME), false));
        assertEquals(Step.NOTHING, watch.next(at("100.101.9.9", HOME), false));
    }

    @Test
    public void tailscaleComingUpForTheFirstTimeIsTold() {
        watch.next(at("", HOME), false);
        assertEquals(Step.ANNOUNCE, watch.next(at(TAILSCALE, HOME), true));
    }

    @Test
    public void bothChangingAtOnceAdvertisesWhichAlsoTellsThePhones() {
        watch.next(at(TAILSCALE, HOME), false);
        assertEquals(Step.READVERTISE, watch.next(at("100.101.9.9", "192.168.1.77"), false));
    }

    @Test
    public void losingANetworkIsNothingToAdvertise() {
        watch.next(at(TAILSCALE, HOME), false);
        assertEquals(Step.NOTHING, watch.next(at(TAILSCALE, ""), false));
        assertEquals(Step.NOTHING, watch.next(at("", ""), false));
    }

    @Test
    public void comingBackWithTheSameAddressOnlySearches() {
        watch.next(at(TAILSCALE, HOME), false);
        watch.next(at("", ""), false);
        assertEquals(Step.SEARCH, watch.next(at(TAILSCALE, HOME), true));
    }

    @Test
    public void joiningAWifiAfterStartingWithoutOneIsAdvertised() {
        assertEquals(Step.NOTHING, watch.next(at("", ""), false));
        assertEquals(Step.READVERTISE, watch.next(at("", HOME), true));
    }

    @Test
    public void unreadableAddressesAreNoChange() {
        watch.next(at(TAILSCALE, HOME), false);
        assertEquals(Step.NOTHING, watch.next(null, false));
        assertEquals(Step.NOTHING, watch.next(at(null, null), false));
        assertEquals(Step.SEARCH, watch.next(null, true));
    }
}
