package com.liskovsoft.smartyoutubetv2.common.prefs;

import android.annotation.SuppressLint;
import android.content.Context;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.misc.DialTrustStore;
import com.liskovsoft.smartyoutubetv2.common.prefs.common.DataChangeBase;

import java.util.UUID;

public class RemoteControlData extends DataChangeBase {
    private static final String DEVICE_LINK_DATA = "device_link_data";
    @SuppressLint("StaticFieldLeak")
    private static RemoteControlData sInstance;
    private final Context mContext;
    private final AppPrefs mAppPrefs;
    private boolean mIsDeviceLinkEnabled;
    private boolean mIsRunInBackgroundEnabled;
    private boolean mIsFinishOnDisconnectEnabled;
    private boolean mIsConnectMessagesEnabled;
    private boolean mIsRemoteHistoryDisabled;
    private Video mLastVideo;
    private boolean mIsConnectedBefore;
    private boolean mIsDialEnabled;
    private final DialTrustStore mDialTrust = new DialTrustStore(); // SmartFin: phones allowed to cast without asking
    private String mDialUdn;

    private RemoteControlData(Context context) {
        mContext = context;
        mAppPrefs = AppPrefs.instance(mContext);
        restoreState();
    }

    public static RemoteControlData instance(Context context) {
        if (sInstance == null) {
            sInstance = new RemoteControlData(context.getApplicationContext());
        }

        return sInstance;
    }

    public void enableDeviceLink(boolean select) {
        mIsDeviceLinkEnabled = select;
        persistState();
    }

    public boolean isDeviceLinkEnabled() {
        // Merge device link and background service (saves memory)
        return mIsDeviceLinkEnabled;
    }

    public void enableFinishOnDisconnect(boolean enable) {
        mIsFinishOnDisconnectEnabled = enable;
        persistState();
    }

    public boolean isFinishOnDisconnectEnabled() {
        return mIsFinishOnDisconnectEnabled;
    }

    public void enableConnectMessages(boolean enable) {
        mIsConnectMessagesEnabled = enable;
        persistState();
    }

    public boolean isConnectMessagesEnabled() {
        return mIsConnectMessagesEnabled;
    }

    public void disableRemoteHistory(boolean disable) {
        mIsRemoteHistoryDisabled = disable;
        persistState();
    }

    public boolean isRemoteHistoryDisabled() {
        return mIsRemoteHistoryDisabled;
    }

    public Video getLastVideo() {
        return mLastVideo;
    }

    public void setLastVideo(Video video) {
        mLastVideo = video;
        persistState();
    }

    public void enableDial(boolean enable) {
        mIsDialEnabled = enable;
        persistState();
    }

    /**
     * SmartFin: casting (DIAL) phones the user chose to "Always allow", see {@link DialTrustStore}
     */
    public boolean isDialTrustedHost(String host) {
        return mDialTrust.isTrustedHost(host, System.currentTimeMillis());
    }

    public void addDialTrustedHost(String host) {
        mDialTrust.trustHost(host, System.currentTimeMillis());
        persistState();
    }

    public void addDialTrustedPhone(String host, String deviceId) {
        mDialTrust.trustPhone(host, deviceId, System.currentTimeMillis());
        persistState();
    }

    public void allowDialPhoneOnce(String deviceId) {
        mDialTrust.allowOnce(deviceId);
    }

    public void onDialPairing(String host) {
        mDialTrust.onPairing(host, System.currentTimeMillis());
    }

    /**
     * @return address of the phone if it isn't known and a trusted address has paired, otherwise null
     */
    public String checkDialPhone(String deviceId) {
        String host = mDialTrust.onPhoneJoined(deviceId, System.currentTimeMillis());
        if (host == null) {
            persistState(); // the id or the time of the last use may have changed
        }
        return host;
    }

    public void clearDialTrustedHosts() {
        mDialTrust.clear();
        persistState();
    }

    public int getDialTrustedHostCount() {
        return mDialTrust.size();
    }

    public boolean isDialEnabled() {
        return mIsDialEnabled;
    }

    /**
     * The lounge listener (background service) is needed for "Link with TV code" and for casting over DIAL.
     */
    public boolean isRemoteListeningEnabled() {
        return mIsDeviceLinkEnabled || mIsDialEnabled;
    }

    /**
     * Stable unique device name for DIAL discovery.
     */
    public String getDialUdn() {
        if (mDialUdn == null) {
            mDialUdn = UUID.randomUUID().toString();
            persistState();
        }
        return mDialUdn;
    }

    public void setConnectedBefore(boolean connected) {
        mIsConnectedBefore = connected;
        persistState();
    }

    public boolean isConnectedBefore() {
        return mIsConnectedBefore;
    }

    private void restoreState() {
        String data = mAppPrefs.getData(DEVICE_LINK_DATA);

        String[] split = Helpers.splitData(data);

        // null
        // null
        mIsDeviceLinkEnabled = Helpers.parseBoolean(split, 2, false);
        mIsFinishOnDisconnectEnabled = Helpers.parseBoolean(split, 3, false);
        mIsConnectMessagesEnabled = Helpers.parseBoolean(split, 4, false);
        mIsRemoteHistoryDisabled = Helpers.parseBoolean(split, 5, false);
        mLastVideo = Helpers.parseItem(split, 6, Video::fromString);
        mIsConnectedBefore = Helpers.parseBoolean(split, 7, false);
        mIsDialEnabled = Helpers.parseBoolean(split, 8, false);
        mDialUdn = Helpers.parseStr(split, 9);
        mDialTrust.restore(Helpers.parseStrList(split, 10), System.currentTimeMillis());
    }

    private void persistState() {
        mAppPrefs.setData(DEVICE_LINK_DATA, Helpers.mergeData(
                null, null, mIsDeviceLinkEnabled, mIsFinishOnDisconnectEnabled, mIsConnectMessagesEnabled,
                mIsRemoteHistoryDisabled, mLastVideo, mIsConnectedBefore, mIsDialEnabled, mDialUdn, Helpers.mergeList(mDialTrust.save())
        ));

        onDataChange();
    }
}
