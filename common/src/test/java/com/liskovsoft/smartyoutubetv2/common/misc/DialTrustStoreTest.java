package com.liskovsoft.smartyoutubetv2.common.misc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;

public class DialTrustStoreTest {
    private static final long NOW = 1_800_000_000_000L;
    private static final String HOST = "192.168.1.5";
    private static final String HOST2 = "192.168.1.6";
    private final DialTrustStore mStore = new DialTrustStore();

    private void trustAndJoin(String host, String id) {
        mStore.trustHost(host, NOW);
        mStore.onPairing(host, NOW);
        assertNull(mStore.onPhoneJoined(id, NOW + 1_000));
    }

    @Test
    public void samePhoneIsAccepted() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST, NOW + 10_000);
        assertNull(mStore.onPhoneJoined("phone-a", NOW + 12_000));
        assertTrue(mStore.isTrustedHost(HOST, NOW + 12_000));
    }

    @Test
    public void otherDeviceWithTheSameAddressIsReported() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST, NOW + 10_000);
        assertEquals(HOST, mStore.onPhoneJoined("intruder", NOW + 12_000));
        // asking again doesn't help
        assertEquals(HOST, mStore.onPhoneJoined("intruder", NOW + 13_000));
        // no id isn't a match either
        assertEquals(HOST, mStore.onPhoneJoined(null, NOW + 13_000));
    }

    @Test
    public void trustedPhoneMayJoinAfterAnother() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST, NOW + 10_000);
        assertEquals(HOST, mStore.onPhoneJoined("linked-tablet", NOW + 11_000));
        assertNull(mStore.onPhoneJoined("phone-a", NOW + 12_000));
    }

    @Test
    public void knownPhoneKeepsTrustAtNewAddress() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST2, NOW + 10_000); // allowed once on the TV
        assertNull(mStore.onPhoneJoined("phone-a", NOW + 12_000));
        assertTrue(mStore.isTrustedHost(HOST2, NOW + 12_000));
        assertFalse(mStore.isTrustedHost(HOST, NOW + 12_000));
        assertEquals(1, mStore.size());
    }

    @Test
    public void approvedReplacementTakesTheAddress() {
        trustAndJoin(HOST, "phone-a");
        mStore.trustPhone(HOST, "phone-b", NOW);
        mStore.onPairing(HOST, NOW);
        assertNull(mStore.onPhoneJoined("phone-b", NOW));
        assertEquals(2, mStore.size());
    }

    @Test
    public void phonesLinkedWithTheTvCodeAreNotChecked() {
        trustAndJoin(HOST, "phone-a");
        assertNull(mStore.onPhoneJoined("linked-tablet", NOW + 2_000));
        mStore.onPairing(HOST, NOW);
        assertNull(mStore.onPhoneJoined("linked-tablet", NOW + DialTrustStore.JOIN_WINDOW_MS + 1));
    }

    @Test
    public void trustExpires() {
        trustAndJoin(HOST, "phone-a");
        assertTrue(mStore.isTrustedHost(HOST, NOW + DialTrustStore.MAX_UNUSED_MS));
        assertFalse(mStore.isTrustedHost(HOST, NOW + DialTrustStore.MAX_UNUSED_MS + 2_000));
        assertEquals(0, mStore.size());
    }

    @Test
    public void savedAndOldDataIsRestored() {
        trustAndJoin(HOST, "phone-a");
        DialTrustStore restored = new DialTrustStore();
        restored.restore(mStore.save(), NOW);
        restored.onPairing(HOST, NOW);
        assertEquals(HOST, restored.onPhoneJoined("intruder", NOW));

        restored.restore(Arrays.asList("10.0.0.2", "", "a|b|c"), NOW);
        assertEquals(1, restored.size());
        assertTrue(restored.isTrustedHost("10.0.0.2", NOW));
    }
}
