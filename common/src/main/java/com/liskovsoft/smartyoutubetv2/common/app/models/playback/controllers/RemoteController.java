package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import androidx.annotation.Nullable;
import com.liskovsoft.mediaserviceinterfaces.ServiceManager;
import com.liskovsoft.mediaserviceinterfaces.RemoteControlService;
import com.liskovsoft.mediaserviceinterfaces.data.Command;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.helpers.MessageHelpers;
import com.liskovsoft.sharedutils.mylogger.Log;
import com.liskovsoft.sharedutils.rx.RxHelper;
import com.liskovsoft.smartyoutubetv2.common.R;
import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.BasePlayerController;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerConstants;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.manager.PlayerUI;
import com.liskovsoft.smartyoutubetv2.common.exoplayer.selector.FormatItem;
import com.liskovsoft.smartyoutubetv2.common.prefs.common.DataChangeBase.OnDataChange;
import com.liskovsoft.smartyoutubetv2.common.prefs.RemoteControlData;
import com.liskovsoft.smartyoutubetv2.common.utils.IntentExtractor;
import com.liskovsoft.smartyoutubetv2.common.utils.Utils;
import com.liskovsoft.youtubeapi.service.YouTubeServiceManager;
import io.reactivex.disposables.Disposable;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.OptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.models.playback.ui.UiOptionItem;
import com.liskovsoft.smartyoutubetv2.common.app.presenters.AppDialogPresenter;
import com.liskovsoft.smartyoutubetv2.common.misc.MotherActivity;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class RemoteController extends BasePlayerController implements OnDataChange {
    private static final String TAG = RemoteController.class.getSimpleName();
    private static final long APP_INIT_DELAY_MS = 10_000;
    private final Runnable mStartListeningInt = this::startListeningInt;
    private final RemoteControlService mRemoteControlService;
    private final RemoteControlData mRemoteControlData;
    private Disposable mListeningAction;
    private Disposable mPostStartPlayAction;
    private Disposable mPostStateAction;
    private Disposable mPostVolumeAction;
    private boolean mConnected;
    private long mNewVideoPositionMs;
    private Disposable mActionDown;
    private Disposable mActionUp;
    private ContentObserver mVolumeObserver;
    private long mVolumeSelfChangeMs;
    // SmartFin: a phone waiting for approval, see isBlocked
    private static final long BLOCKED_ASK_INTERVAL_MS = 30_000;
    private static final long SESSION_CLOSE_MS = 90_000; // longer than the read timeout of the session
    private final Map<String, BlockedPhone> mBlockedPhones = new LinkedHashMap<>(); // by the id of the phone
    private long mBlockedAskedMs;
    private boolean mIsDisconnecting;

    private static class BlockedPhone {
        String host;
        String id;
        String name;
    }

    public RemoteController(Context context) {
        // Start receiving a commands as early as possible
        ServiceManager service = YouTubeServiceManager.instance();
        mRemoteControlService = service.getRemoteControlService();
        mRemoteControlData = RemoteControlData.instance(context);
        mRemoteControlData.setOnChange(this);
        tryListening();
    }

    @Override
    public void onDataChange() {
        tryListening();
    }

    @Override
    public void onNewVideo(Video item) {
        if (item != null) {
            Log.d(TAG, "Open video. Is remote connected: %s", mConnected);
            item.isRemote = mConnected;
        }
    }

    @Override
    public void onInit() {
        tryListening();
    }

    @Override
    public void onViewResumed() {
        tryListening();
    }

    @Override
    public void onVideoLoaded(Video item) {
        if (getPlayer() == null) {
            return;
        }

        if (mNewVideoPositionMs > 0) {
            getPlayer().setPositionMs(mNewVideoPositionMs);
            mNewVideoPositionMs = 0;
        }

        postStartPlaying(item, getPlayer().getPlayWhenReady() ? RemoteControlService.STATE_PLAYING : RemoteControlService.STATE_PAUSED);
        if (mConnected) {
            mRemoteControlData.setLastVideo(item);
        }
    }

    @Override
    public void onPlay() {
        postPlayState(RemoteControlService.STATE_PLAYING);
    }

    @Override
    public void onPause() {
        postPlayState(RemoteControlService.STATE_PAUSED);
    }

    @Override
    public void onPlayEnd() {
        switch (getPlayerData().getPlaybackMode()) {
            // The IDLE state just hangs phone's current video (spinning circle)
            case PlayerConstants.PLAYBACK_MODE_CLOSE:
            case PlayerConstants.PLAYBACK_MODE_PAUSE:
            case PlayerConstants.PLAYBACK_MODE_ALL:
                postPlayState(RemoteControlService.STATE_PAUSED);
                break;
            case PlayerConstants.PLAYBACK_MODE_ONE:
                postStartPlaying(getVideo(), RemoteControlService.STATE_PLAYING);
                break;
        }
    }

    @Override
    public void onTrackSelected(FormatItem track) {
        if (track.getType() == FormatItem.TYPE_SUBTITLE) {
            if (getPlayer() == null) {
                return;
            }
            Log.d(TAG, "Subtitle track changed, %s", track);
            // Post subtitle change immediately when user select subtitle track.
            postSubtitleChange(track.getFormatId(), track.getLanguage());
        }
    }

    @Override
    public void onEngineReleased() {
        // The IDLE state just hangs phone's current video (spinning circle)
        postPlayState(RemoteControlService.STATE_PAUSED);
        // Below doesn't work on Vanced
        //postStartPlaying(null);
    }

    @Override
    public void onFinish() {
        // User action detected. Hide remote playlist.
        mConnected = false;
    }

    private void postStartPlaying(@Nullable Video item, int state) {
        if (isRemoteDisabled()) {
            return;
        }

        String videoId = null;
        long positionMs = -1;
        long durationMs = -1;

        if (item != null && getPlayer() != null) {
            videoId = item.videoId;
            positionMs = getPlayer().getPositionMs();
            durationMs = getPlayer().getDurationMs();
        }

        postStartPlaying(videoId, positionMs, durationMs, state);
    }

    private void postStartPlaying(String videoId, long positionMs, long durationMs, int state) {
        if (isRemoteDisabled()) {
            return;
        }

        RxHelper.disposeActions(mPostStartPlayAction);

        mPostStartPlayAction = RxHelper.execute(
                mRemoteControlService.postStartPlayingObserve(videoId, positionMs, durationMs, state)
        );
    }

    private void postState(long positionMs, long durationMs, int state) {
        if (isRemoteDisabled()) {
            return;
        }

        RxHelper.disposeActions(mPostStateAction);

        mPostStateAction = RxHelper.execute(
                mRemoteControlService.postStateChangeObserve(positionMs, durationMs, state)
        );
    }

    private void postVolumeChange(int volume) {
        if (isRemoteDisabled()) {
            return;
        }

        RxHelper.disposeActions(mPostVolumeAction);

        mPostVolumeAction = RxHelper.execute(
                mRemoteControlService.postVolumeChangeObserve(volume)
        );
    }

    private void postSubtitleChange(String vssId, String languageCode) {
        if (isRemoteDisabled()) {
            return;
        }

        RxHelper.disposeActions(mPostStateAction);
        mPostStateAction = RxHelper.execute(
                mRemoteControlService.postSubtitleChangeObserve(vssId, languageCode)
        );
    }

    private void postPlayState(int state) {
        if (getPlayer() == null) {
            return;
        }

        postState(getPlayer().getPositionMs(), getPlayer().getDurationMs(), state);
    }

    private void postSeek(long positionMs) {
        postState(positionMs, getPlayer().getDurationMs(), getPlayer().isPlaying() ? RemoteControlService.STATE_PLAYING : RemoteControlService.STATE_PAUSED);
    }

    private void postIdle() {
        postState(-1, -1, RemoteControlService.STATE_IDLE);
    }

    private void tryListening() {
        if (mRemoteControlData.isRemoteListeningEnabled()) {
            startListening();
        } else {
            stopListening();
        }
    }

    private void startListening() {
        if (mListeningAction != null && !mListeningAction.isDisposed()) {
            return;
        }

        Utils.postDelayed(mStartListeningInt, APP_INIT_DELAY_MS);
    }

    private void startListeningInt() {
        if (mListeningAction != null && !mListeningAction.isDisposed()) {
            return;
        }

        mListeningAction = mRemoteControlService.getCommandObserve()
                .subscribe(
                        this::processCommand,
                        error -> {
                            String msg = "startListening error: " + error.getMessage();
                            Log.e(TAG, msg);
                            MessageHelpers.showLongMessage(getContext(), msg);
                        },
                        () -> {
                            // Some users seeing this.
                            // This msg couldn't appear in normal situation.
                            Log.d(TAG, "Remote session has been closed");
                            //MessageHelpers.showMessage(getActivity(), R.string.remote_session_closed);
                        }
                );
    }

    private void stopListening() {
        RxHelper.disposeActions(mListeningAction, mPostStartPlayAction, mPostStateAction, mPostVolumeAction);
        unregisterVolumeObserver();
        Utils.removeCallbacks(mStartListeningInt);
    }

    /**
     * SmartFin: second half of the casting handshake (see DialTrustStore). A phone that may only pretend to be a trusted one can't
     * control the TV until it's approved on the screen. A command doesn't tell which phone sent it, so all of them wait while such
     * a phone is connected.
     */
    private boolean isBlocked(Command command) {
        String id = command.getDeviceId() != null ? command.getDeviceId() : "";

        if (command.getType() == Command.TYPE_CONNECTED) {
            String host = mRemoteControlData.checkDialPhone(command.getDeviceId());
            if (host != null) {
                Log.e(TAG, "Unknown phone after a trusted address paired. Waiting for approval");
                BlockedPhone phone = new BlockedPhone();
                phone.host = host;
                phone.id = command.getDeviceId();
                phone.name = command.getDeviceName();
                if (mBlockedPhones.put(id, phone) == null) {
                    mBlockedAskedMs = 0;
                }
            }
        } else if (command.getType() == Command.TYPE_DISCONNECTED) {
            if (mBlockedPhones.remove(id) != null) {
                return true; // it has never been connected for the user
            }
        }

        if (mBlockedPhones.isEmpty() && !mIsDisconnecting) {
            return false;
        }

        askToAllowPhone();

        return true;
    }

    private void askToAllowPhone() {
        long nowMs = System.currentTimeMillis();

        if (mIsDisconnecting || mBlockedPhones.isEmpty() || nowMs - mBlockedAskedMs < BLOCKED_ASK_INTERVAL_MS) {
            return;
        }

        mBlockedAskedMs = nowMs;

        MotherActivity activity = MotherActivity.getForegroundActivity();

        if (activity == null || activity.isFinishing()) {
            MessageHelpers.showLongMessage(getContext(), R.string.dial_open_app_to_allow);
            return;
        }

        BlockedPhone phone = mBlockedPhones.values().iterator().next();
        String key = phone.id != null ? phone.id : "";
        AppDialogPresenter dialog = AppDialogPresenter.instance(activity);
        String title = activity.getString(R.string.dial_new_device_title, phone.name != null ? phone.name : phone.host);

        List<OptionItem> options = new ArrayList<>();
        options.add(UiOptionItem.from(activity.getString(R.string.dial_allow_once), option -> {
            dialog.goBack();
            mRemoteControlData.allowDialPhoneOnce(phone.id);
            onPhoneAllowed(key);
        }));
        options.add(UiOptionItem.from(activity.getString(R.string.dial_always_allow), option -> {
            dialog.goBack();
            mRemoteControlData.addDialTrustedPhone(phone.host, phone.id);
            onPhoneAllowed(key);
        }));
        options.add(UiOptionItem.from(activity.getString(R.string.dial_deny_disconnect), option -> {
            dialog.goBack();
            disconnectAllPhones();
        }));

        dialog.appendStringsCategory(title, options);
        dialog.showDialog(title);
    }

    private void onPhoneAllowed(String key) {
        mBlockedPhones.remove(key);
        mBlockedAskedMs = 0; // the next one, if any
    }

    /**
     * YouTube has no command to disconnect one phone, so this TV gets a new session id. Commands of the old session are ignored
     * until it's closed.
     */
    private void disconnectAllPhones() {
        mIsDisconnecting = true;
        mBlockedPhones.clear(); // NOTE: one that joins meanwhile stays blocked
        RxHelper.execute(mRemoteControlService.resetDataObserve());
        Utils.postDelayed(() -> mIsDisconnecting = false, SESSION_CLOSE_MS);
    }

    private void processCommand(Command command) {
        if (isBlocked(command)) {
            return;
        }

        switch (command.getType()) {
            case Command.TYPE_IDLE:
            case Command.TYPE_UNDEFINED:
            case Command.TYPE_UPDATE_PLAYLIST:
                break;
            case Command.TYPE_STOP:
            case Command.TYPE_DISCONNECTED:
                mConnected = false;
                break;
            default:
                mConnected = true;
        }

        Log.d(TAG, "Is remote connected: %s, command type: %s", mConnected, command.getType());

        switch (command.getType()) {
            case Command.TYPE_OPEN_VIDEO:
                if (!IntentExtractor.isValid(command.getVideoId())) { // SmartFin: reject malformed ids from the remote
                    Log.e(TAG, "Remote command rejected: invalid video id");
                    break;
                }
                if (getPlayer() != null) {
                    getPlayer().showOverlay(false);
                }
                movePlayerToForeground();
                Video newVideo = Video.from(command.getVideoId());
                newVideo.remotePlaylistId = command.getPlaylistId();
                newVideo.playlistIndex = command.getPlaylistIndex();
                newVideo.isRemote = true;
                mNewVideoPositionMs = command.getCurrentTimeMs();
                openNewVideo(newVideo);
                break;
            case Command.TYPE_SUBTITLES:
                if (!IntentExtractor.isValid(command.getVideoId())) { // SmartFin: reject malformed ids from the remote
                    Log.e(TAG, "Remote command rejected: invalid video id");
                    break;
                }
                if (getPlayer() != null) {
                    getPlayer().showOverlay(false);
                }
                movePlayerToForeground();
                Video subsVideo = Video.from(command.getVideoId());
                if (Helpers.equals(getVideo(), subsVideo)) {
                    subsVideo = getVideo();
                }
                subsVideo.remotePlaylistId = command.getPlaylistId();
                subsVideo.playlistIndex = command.getPlaylistIndex();
                subsVideo.isRemote = true;
                mNewVideoPositionMs = command.getCurrentTimeMs();

                String langCode = command.getSubLanguageCode();
                if (langCode != null && !langCode.trim().isEmpty() && getPlayer() != null) {
                    List<FormatItem> subs = getPlayer().getSubtitleFormats();
                    if (subs != null) {
                        FormatItem selected = null;
                        for (FormatItem item : subs) {
                            Locale languageLocale = new Locale(langCode);
                            String currentLocale = languageLocale.getDisplayLanguage().toLowerCase();
                            if (item.getLanguage() != null && item.getLanguage().toLowerCase().contains(currentLocale)) {
                                selected = item;
                                break;
                            }
                        }

                        if (selected != null) {
                            getPlayer().setFormat(selected);
                        }
                    }
                    getPlayer().showSubtitles(true);
                    getPlayer().setButtonState(R.id.lb_control_closed_captioning, PlayerUI.BUTTON_ON);
                    //getMainController().onButtonClicked(R.id.lb_control_closed_captioning, PlayerUI.BUTTON_OFF);
                 } else if (getPlayer() != null) {
                    getPlayer().showSubtitles(false);
                    getPlayer().setButtonState(R.id.lb_control_closed_captioning, PlayerUI.BUTTON_OFF);
                    //getMainController().onButtonClicked(R.id.lb_control_closed_captioning, PlayerUI.BUTTON_ON);
                 }
                 openNewVideo(subsVideo);
                 break;
            case Command.TYPE_UPDATE_PLAYLIST:
                if (getPlayer() != null && mConnected) {
                    Video video = getVideo();
                    // Ensure that remote playlist already playing
                    if (video != null && video.remotePlaylistId != null) {
                        video.remotePlaylistId = command.getPlaylistId();
                        video.playlistParams = null;
                        video.isRemote = true;
                        getController(SuggestionsController.class).loadSuggestions(video);
                    }
                }
                break;
            case Command.TYPE_SEEK:
                if (getPlayer() != null) {
                    getPlayer().showOverlay(false);
                    movePlayerToForeground();
                    getPlayer().setPositionMs(command.getCurrentTimeMs());
                    postSeek(command.getCurrentTimeMs());
                } else {
                    openNewVideo(getVideo());
                }
                break;
            case Command.TYPE_PLAY:
                if (getPlayer() != null) {
                    movePlayerToForeground();
                    getPlayer().setPlayWhenReady(true);
                    //postStartPlaying(getController().getVideo(), true);
                    postPlayState(RemoteControlService.STATE_PLAYING);
                } else {
                    // Already connected
                    openNewVideo(getVideo() != null ? getVideo() : mRemoteControlData.getLastVideo());
                }
                break;
            case Command.TYPE_PAUSE:
                if (getPlayer() != null) {
                    movePlayerToForeground();
                    getPlayer().setPlayWhenReady(false);
                    //postStartPlaying(getController().getVideo(), false);
                    postPlayState(RemoteControlService.STATE_PAUSED);
                } else {
                    // Already connected
                    openNewVideo(getVideo() != null ? getVideo() : mRemoteControlData.getLastVideo());
                }
                break;
            case Command.TYPE_NEXT:
                if (getMainController() != null) {
                    movePlayerToForeground();
                    getController(VideoLoaderController.class).loadNext();
                } else {
                    openNewVideo(getVideo());
                }
                break;
            case Command.TYPE_PREVIOUS:
                if (getMainController() != null && getPlayer() != null) {
                    movePlayerToForeground();
                    // Switch immediately. Skip position reset logic.
                    getController(VideoLoaderController.class).loadPrevious();
                } else {
                    openNewVideo(getVideo());
                }
                break;
            case Command.TYPE_GET_STATE:
                if (getPlayer() != null) {
                    getViewManager().moveAppToForeground();
                    postStartPlaying(getVideo(), getPlayer().isPlaying() ? RemoteControlService.STATE_PLAYING : RemoteControlService.STATE_PAUSED);
                } else {
                    postStartPlaying(null, RemoteControlService.STATE_PAUSED);
                }
                break;
            case Command.TYPE_VOLUME:
                int volume = command.getVolume();

                if (command.getDelta() != -1) { // using phone volume sliders
                    volume = Utils.getVolume(getContext(), getPlayer()) + command.getDelta();
                }

                Utils.setVolume(getContext(), getPlayer(), volume);
                mVolumeSelfChangeMs = System.currentTimeMillis();

                if (command.getDelta() != -1) { // using phone volume sliders
                    postVolumeChange(Utils.getVolume(getContext(), getPlayer()));
                } else {
                    postVolumeChange(volume);
                }
                break;
            case Command.TYPE_STOP:
                // Close player
                if (getPlayer() != null) {
                    getPlayer().finish();
                }
                //// Finish the app
                //if (getActivity() != null) {
                //    ViewManager.instance(getActivity()).properlyFinishTheApp(getActivity());
                //}
                break;
            case Command.TYPE_CONNECTED:
                //movePlayerToForeground();
                // NOTE: there are possible false calls when mobile client unloaded from the memory.
                //if (getActivity() != null && mRemoteControlData.isFinishOnDisconnectEnabled()) {
                //    // NOTE: It's not a good idea to remember connection state (mConnected) at this point.
                //    Utils.moveAppToForeground(getActivity());
                //    MessageHelpers.showLongMessage(getActivity(), getActivity().getString(R.string.device_connected, command.getDeviceName()));
                //}
                //if (mRemoteControlData.isConnectMessagesEnabled()) {
                //    MessageHelpers.showLongMessage(getActivity(), getActivity().getString(R.string.device_connected, command.getDeviceName()));
                //}
                registerVolumeObserver();
                mRemoteControlData.setConnectedBefore(true);
                break;
            case Command.TYPE_DISCONNECTED:
                // NOTE: there are possible false calls when mobile client unloaded from the memory.
                if (getContext() != null && mRemoteControlData.isFinishOnDisconnectEnabled()) {
                    // NOTE: It's not a good idea to remember connection state (mConnected) at this point.
                    MessageHelpers.showLongMessage(getContext(), getContext().getString(R.string.device_disconnected, command.getDeviceName()));
                    Utils.properlyFinishTheApp(getContext());
                }
                //if (mRemoteControlData.isConnectMessagesEnabled()) {
                //    MessageHelpers.showLongMessage(getContext(), getContext().getString(R.string.device_disconnected, command.getDeviceName()));
                //}
                unregisterVolumeObserver();
                mRemoteControlData.setConnectedBefore(false);
                break;
            case Command.TYPE_IDLE:
                // Already connected
                if (isConnectedBefore()) {
                    registerVolumeObserver();
                }
                break;
            case Command.TYPE_DPAD:
                int key = KeyEvent.KEYCODE_UNKNOWN;
                boolean isLongAction = false;
                switch (command.getKey()) {
                    case Command.KEY_UP:
                        key = KeyEvent.KEYCODE_DPAD_UP;
                        break;
                    case Command.KEY_DOWN:
                        key = KeyEvent.KEYCODE_DPAD_DOWN;
                        break;
                    case Command.KEY_LEFT:
                        key = KeyEvent.KEYCODE_DPAD_LEFT;
                        isLongAction = true; // enable fast seeking
                        break;
                    case Command.KEY_RIGHT:
                        key = KeyEvent.KEYCODE_DPAD_RIGHT;
                        isLongAction = true; // enable fast seeking
                        break;
                    case Command.KEY_ENTER:
                        key = KeyEvent.KEYCODE_DPAD_CENTER;
                        break;
                    case Command.KEY_BACK:
                        key = KeyEvent.KEYCODE_BACK;
                        break;
                }
                if (key != KeyEvent.KEYCODE_UNKNOWN) {
                    RxHelper.disposeActions(mActionDown, mActionUp);

                    final int resultKey = key;

                    if (isLongAction) {
                        mActionDown = RxHelper.runAsync(() ->
                                Utils.sendKey(new KeyEvent(KeyEvent.ACTION_DOWN, resultKey)));
                        mActionUp = RxHelper.runAsync(() ->
                                Utils.sendKey(new KeyEvent(KeyEvent.ACTION_UP, resultKey)), 500);
                    } else {
                        mActionDown = RxHelper.runAsync(() -> Utils.sendKey(resultKey));
                    }
                }
                break;
            case Command.TYPE_VOICE:
                if (command.isVoiceStarted()) {
                    getSearchPresenter().startVoice();
                } else {
                    getSearchPresenter().forceFinish();
                }
                break;
        }
    }

    private void openNewVideo(Video newVideo) {
        if (Video.equals(getVideo(), newVideo) && getViewManager().isPlayerInForeground() && getPlayer() != null) { // same video already playing
            if (mNewVideoPositionMs > 0) {
                getPlayer().setPositionMs(mNewVideoPositionMs);
                mNewVideoPositionMs = 0;
            }
            postStartPlaying(getVideo(), getPlayer().isPlaying() ? RemoteControlService.STATE_PLAYING : RemoteControlService.STATE_PAUSED);
        } else if (newVideo != null) {
            newVideo.isRemote = true;
            getPlaybackPresenter().openVideo(newVideo);
        }
    }

    private void movePlayerToForeground() {
        getViewManager().movePlayerToForeground();
        // Device wake fix when player isn't started yet or been closed
        if (getPlayer() == null || !Utils.checkActivity(getActivity())) {
            //new Handler(Looper.myLooper()).postDelayed(() -> getViewManager().movePlayerToForeground(), 5_000);
            Utils.postDelayed(() -> getViewManager().movePlayerToForeground(), 5_000);
        }
    }

    private void registerVolumeObserver() {
        if (mVolumeObserver != null) {
            return;
        }

        mVolumeObserver = new ContentObserver(Utils.sHandler) {
            @Override
            public void onChange(boolean selfChange) {
                if (System.currentTimeMillis() - mVolumeSelfChangeMs > 1_000) {
                    postVolumeChange(Utils.getVolume(getContext(), getPlayer()));
                }
            }
        };
        Utils.registerAudioObserver(getContext(), mVolumeObserver);

        postVolumeChange(Utils.getVolume(getContext(), getPlayer()));
    }

    private void unregisterVolumeObserver() {
        if (mVolumeObserver != null) {
            Utils.unregisterAudioObserver(getContext(), mVolumeObserver);
            mVolumeObserver = null;
        }
    }

    private boolean isConnectedBefore() {
        return mConnected || mRemoteControlData.isConnectedBefore();
    }

    private boolean isRemoteDisabled() {
        return !mRemoteControlData.isRemoteListeningEnabled() || !isConnectedBefore() || isEmbedPlayer();
    }
}
