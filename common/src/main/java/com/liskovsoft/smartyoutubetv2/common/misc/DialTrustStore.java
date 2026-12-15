package com.liskovsoft.smartyoutubetv2.common.misc;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * SmartFin: the phones the user chose to "Always allow" for casting (DIAL).<br/>
 * A DIAL request carries nothing that identifies the phone except its LAN address, and a router may give that address to
 * another device later. So the address only starts the pairing. Then the phone joins the YouTube session of this TV, and
 * YouTube tells its id over an encrypted connection that other devices in the network can't see. The second half of the
 * handshake is that this id should match the one remembered for the address.<br/>
 * Plain Java without Android classes, see DialTrustStoreTest.
 */
public class DialTrustStore {
    static final long MAX_UNUSED_MS = 30L * 24 * 60 * 60 * 1_000;
    static final long JOIN_WINDOW_MS = 60_000;
    private static final String DELIM = "|";
    private final List<Phone> mPhones = new ArrayList<>();
    private String mPendingHost;
    private long mPendingSinceMs;

    private static class Phone {
        String host; // null: the address was taken over by another device
        String id; // null: not known yet
        long lastUsedMs;
    }

    /**
     * @return true if the phone at this address may start pairing without asking
     */
    public synchronized boolean isTrustedHost(String host, long nowMs) {
        removeExpired(nowMs);
        return findByHost(host) != null;
    }

    /**
     * The user approved the phone at this address. Its id is learned when it joins.
     */
    public synchronized void trustHost(String host, long nowMs) {
        if (host == null || host.isEmpty() || findByHost(host) != null) {
            return;
        }

        add(host, null, nowMs);
    }

    /**
     * The user approved a phone that had already joined
     */
    public synchronized void trustPhone(String host, String id, long nowMs) {
        release(host);
        Phone phone = findById(id);

        if (phone != null) {
            phone.host = host;
            phone.lastUsedMs = nowMs;
        } else if (host != null) {
            add(host, id, nowMs);
        }
    }

    /**
     * Pairing started for the phone at this address: the next phone that joins should be that one
     */
    public synchronized void onPairing(String host, long nowMs) {
        mPendingHost = host;
        mPendingSinceMs = nowMs;
    }

    /**
     * A phone joined the session.
     * @return the address if an unknown phone came from the address of a trusted one, otherwise null
     */
    public synchronized String onPhoneJoined(String id, long nowMs) {
        String host = mPendingHost;

        if (host == null || nowMs - mPendingSinceMs > JOIN_WINDOW_MS) { // e.g. a phone linked with the TV code
            mPendingHost = null;
            return null;
        }

        Phone expected = findByHost(host);
        Phone known = findById(id);

        if (known != null) { // the right phone, maybe at a new address
            mPendingHost = null;
            if (known != expected) {
                release(host);
                known.host = host;
            }
            known.lastUsedMs = nowMs;
            return null;
        }

        if (expected == null) { // allowed once
            mPendingHost = null;
            return null;
        }

        if (expected.id == null) { // first time after "Always allow" (or trusted by an older version): remember the id
            if (id != null && !id.isEmpty()) {
                mPendingHost = null;
                expected.id = id;
                expected.lastUsedMs = nowMs;
            }
            return null;
        }

        // Not cleared: the trusted phone may still join within the window
        return host;
    }

    public synchronized void clear() {
        mPhones.clear();
        mPendingHost = null;
    }

    public synchronized int size() {
        return mPhones.size();
    }

    public synchronized List<String> save() {
        List<String> result = new ArrayList<>();

        for (Phone phone : mPhones) {
            result.add((phone.host != null ? phone.host : "") + DELIM + (phone.id != null ? phone.id : "") + DELIM + phone.lastUsedMs);
        }

        return result;
    }

    /**
     * NOTE: versions before 1.2.0 saved only the address
     */
    public synchronized void restore(List<String> data, long nowMs) {
        mPhones.clear();

        if (data == null) {
            return;
        }

        for (String item : data) {
            if (item == null || item.isEmpty()) {
                continue;
            }

            String[] split = item.split("\\|", -1);

            if (split.length == 1) {
                trustHost(split[0], nowMs);
            } else if (split.length == 3) {
                try {
                    long lastUsedMs = Math.min(Long.parseLong(split[2]), nowMs); // the clock of a TV box may jump
                    add(split[0].isEmpty() ? null : split[0], split[1].isEmpty() ? null : split[1], lastUsedMs);
                } catch (NumberFormatException e) {
                    // broken item: the phone is asked for again
                }
            }
        }

        removeExpired(nowMs);
    }

    private void add(String host, String id, long nowMs) {
        Phone phone = new Phone();
        phone.host = host;
        phone.id = id != null && id.contains(DELIM) ? null : id;
        phone.lastUsedMs = nowMs;
        mPhones.add(phone);
    }

    /**
     * The address now belongs to another device
     */
    private void release(String host) {
        Phone phone = findByHost(host);

        if (phone != null) {
            if (phone.id == null) {
                mPhones.remove(phone);
            } else {
                phone.host = null;
            }
        }
    }

    private void removeExpired(long nowMs) {
        Iterator<Phone> iterator = mPhones.iterator();

        while (iterator.hasNext()) {
            if (nowMs - iterator.next().lastUsedMs > MAX_UNUSED_MS) {
                iterator.remove();
            }
        }
    }

    private Phone findByHost(String host) {
        for (Phone phone : mPhones) {
            if (host != null && host.equals(phone.host)) {
                return phone;
            }
        }

        return null;
    }

    private Phone findById(String id) {
        for (Phone phone : mPhones) {
            if (id != null && !id.isEmpty() && id.equals(phone.id)) {
                return phone;
            }
        }

        return null;
    }
}
