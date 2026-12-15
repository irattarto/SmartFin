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
    public void intruderCannotWaitForTheEndOfTheWindow() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST, NOW + 10_000);
        long late = NOW + 10_000 + DialTrustStore.JOIN_WINDOW_MS + 1;
        assertEquals(HOST, mStore.onPhoneJoined("intruder", late));
        // the right phone doesn't open the door for the others
        assertNull(mStore.onPhoneJoined("phone-a", late));
        assertEquals(HOST, mStore.onPhoneJoined("intruder", late));
        // nor a pairing of a new phone that the user has allowed
        mStore.onPairing(HOST2, late);
        assertNull(mStore.onPhoneJoined("guest", late));
        assertEquals(HOST, mStore.onPhoneJoined("intruder", late));
        assertNull(mStore.onPhoneJoined("guest", late + 1_000_000));
    }

    @Test
    public void allowedOnceIsNotAskedAgain() {
        trustAndJoin(HOST, "phone-a");
        mStore.onPairing(HOST, NOW);
        assertEquals(HOST, mStore.onPhoneJoined("tablet", NOW));
        mStore.allowOnce("tablet");
        assertNull(mStore.onPhoneJoined("tablet", NOW + 1_000_000));
        assertEquals(1, mStore.size());
    }

    @Test
    public void phonesLinkedWithTheTvCodeAreNotCheckedWithoutCasting() {
        DialTrustStore restored = new DialTrustStore();
        trustAndJoin(HOST, "phone-a");
        restored.restore(mStore.save(), NOW);
        assertNull(restored.onPhoneJoined("linked-tablet", NOW + 2_000));
    }

    @Test
    public void brokenIdIsNotSaved() {
        trustAndJoin(HOST, "a|b, c%OB%");
        assertEquals(HOST + "||" + NOW, mStore.save().get(0));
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
