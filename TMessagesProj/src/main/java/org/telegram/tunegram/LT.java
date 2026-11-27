package org.telegram.tunegram;

import android.app.Activity;
import android.text.TextUtils;

import org.telegram.messenger.ChatObject;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;

/**
 * Listen Together: the only class upstream Telegram code calls. Every hook is a no-op
 * (returns false / does nothing) unless a session is active, so upstream behaviour is
 * unchanged outside a session.
 *
 * Command routing (PLAYER-INTEGRATION §0): during a session, intentional commands from the
 * player UI, notification, lock screen and headset reach MediaController's public methods,
 * where these hooks consume them and send them to the core. The core then drives the player
 * through {@link LTPlayer} with {@link #applying} set, so the same calls pass through
 * untouched and nothing is re-broadcast. System pauses (audio focus, calls, unplugged
 * headphones, another video) run with {@link #systemDepth} > 0 and become local
 * interruptions instead of shared pauses.
 */
public final class LT {

    /** True while the adapter applies a core command to MediaController. */
    public static boolean applying;
    /** > 0 while upstream runs a system-originated pause/play (focus, call, noisy, other video). */
    public static int systemDepth;
    /** Interruption reason for the system pause in progress (lt_interrupt_reason). */
    public static int systemReason = 1;
    public static final int REASON_CALL = 1;
    public static final int REASON_OTHER_AUDIO = 2;

    /** Upstream calls this around a system-originated pause/play; always pair with {@link #endSystem}. */
    public static void beginSystem(int reason) {
        systemDepth++;
        systemReason = reason;
    }

    public static void endSystem() {
        if (systemDepth > 0) {
            systemDepth--;
        }
    }

    private LT() {
    }

    static LTSession session() {
        LTSession s = LTSession.current;
        return s != null && s.isActive() ? s : null;
    }

    /** A session exists (also while connecting or reconnecting). */
    public static boolean isActive() {
        return session() != null;
    }

    /** MediaController's playlist is the session queue (explicit order; the player list shows it as is). */
    public static boolean isSessionPlaylist() {
        LTSession s = session();
        return s != null && s.ownsPlaylist();
    }

    /** Keep the music service (and with it the process and the socket) alive during a session. */
    public static boolean keepService() {
        return !applying && session() != null;
    }

    // ------------------------------------------------------------------ MediaController hooks

    public static boolean interceptPlay(MessageObject m) {
        LTSession s = session();
        if (s == null || applying || m == null) {
            return false;
        }
        return s.onPlayRequest(m, systemDepth > 0);
    }

    public static boolean interceptPause(MessageObject m) {
        LTSession s = session();
        if (s == null || applying || m == null) {
            return false;
        }
        return s.onPauseRequest(m, systemDepth > 0);
    }

    /** @param progress 0..1 or -1; @param ms position or -1. */
    public static boolean interceptSeek(MessageObject m, float progress, long ms) {
        LTSession s = session();
        if (s == null || applying || m == null) {
            return false;
        }
        return s.onSeekRequest(m, progress, ms);
    }

    public static boolean interceptNext() {
        LTSession s = session();
        return s != null && !applying && s.onNextRequest();
    }

    public static boolean interceptPrevious() {
        LTSession s = session();
        return s != null && !applying && s.onPreviousRequest();
    }

    public static boolean interceptJump(MessageObject m) {
        LTSession s = session();
        return s != null && !applying && m != null && s.onJumpRequest(m);
    }

    /** A track was tapped somewhere (chat bubble, search, profile list). */
    public static boolean interceptSetPlaylist(MessageObject current) {
        LTSession s = session();
        return s != null && !applying && current != null && s.onSetPlaylistRequest(current);
    }

    /** The user closed the player (mini-player ✕, notification close). */
    public static boolean interceptClose() {
        LTSession s = session();
        if (s == null || applying) {
            return false;
        }
        LTUi.confirmLeave(s);
        return true;
    }

    /** Shuffle/order from the player menu or notification. type: 0 = off, 1 = reverse, 2 = shuffle. */
    public static boolean interceptOrder(int type) {
        LTSession s = session();
        return s != null && !applying && s.onOrderRequest(type);
    }

    /** Player repeat/shuffle menu item ids (AudioPlayerAlert): 1 reverse, 2 shuffle, 3 repeat one, 4 repeat all. */
    public static boolean interceptRepeatMenu(int id) {
        LTSession s = session();
        return s != null && s.onRepeatMenu(id);
    }

    // Last reported music player state (recorded even outside a session, so a session can adopt
    // the track that is already playing without reloading it).
    static long lastAudioDialog;
    static int lastAudioMsgId;
    static int lastAudioState = -1;
    static boolean lastAudioPlayWhenReady;

    static boolean lastAudioIs(MessageObject m, int state) {
        return m != null && m.getDialogId() == lastAudioDialog && m.getId() == lastAudioMsgId && lastAudioState == state;
    }

    /** Player repeat icon: the session's shared repeat mode (0 off, 1 all, 2 one) in a session. */
    public static int repeatModeOr(int fallback) {
        LTSession s = session();
        if (s == null) {
            return fallback;
        }
        return "one".equals(s.model.repeat) ? 2 : "all".equals(s.model.repeat) ? 1 : 0;
    }

    public static boolean shuffleOr(boolean fallback) {
        LTSession s = session();
        return s != null ? s.model.shuffle : fallback;
    }

    public static void onAudioPlayerState(MessageObject m, boolean playWhenReady, int playbackState) {
        if (m != null) {
            lastAudioDialog = m.getDialogId();
            lastAudioMsgId = m.getId();
            lastAudioState = playbackState;
            lastAudioPlayWhenReady = playWhenReady;
        }
        LTSession s = LTSession.current;
        if (s != null && m != null) {
            s.player.onAudioState(m, playWhenReady, playbackState);
        }
    }

    /** @return true if the session handled the end of this track (upstream auto-advance is skipped). */
    public static boolean onAudioPlayerEnded(MessageObject m) {
        LTSession s = session();
        return s != null && m != null && s.player.onEnded(m);
    }

    public static void onAudioPlayerError(MessageObject m) {
        LTSession s = session();
        if (s != null && m != null) {
            s.player.onError(m);
        }
    }

    // ------------------------------------------------------------------ Links and UI hooks

    /** LaunchActivity.onCreate: rejoin the session this device was in when the app was killed or updated. */
    public static void onAppStart(Activity activity) {
        LTSession.resumeSaved(activity);
    }

    /** LaunchActivity.runLinkRequest: t.me/TunegramSyncBot/listen?startapp=<invite>. */
    public static boolean tryHandleInviteLink(Activity activity, int account, String username, String botApp, String startParam) {
        if (TextUtils.isEmpty(startParam) || botApp == null || username == null) {
            return false;
        }
        if (!LTApi.BOT_USERNAME.equalsIgnoreCase(username) || !LTApi.APP_SHORT_NAME.equalsIgnoreCase(botApp)) {
            return false;
        }
        if (!startParam.matches("[A-Za-z0-9_-]{43}")) {
            return false;
        }
        LTSession.join(activity, account, startParam);
        return true;
    }

    /** Invite card (telegram_botapp preview of our link): button title. */
    public static String inviteButtonText(MessageObject m, String fallback) {
        try {
            if (m != null && m.messageOwner != null && m.messageOwner.media != null && m.messageOwner.media.webpage != null) {
                String url = m.messageOwner.media.webpage.url;
                if (url != null && url.toLowerCase().contains("t.me/" + LTApi.BOT_USERNAME.toLowerCase() + "/" + LTApi.APP_SHORT_NAME)) {
                    return "JOIN";
                }
            }
        } catch (Exception ignore) {
        }
        return fallback;
    }

    /** Chat message menu: show "Add to Listen Together queue" for this message. */
    public static boolean canAddToQueue(MessageObject m) {
        LTSession s = session();
        return s != null && m != null && m.isMusic() && m.getId() > 0 && s.canQueueFrom(m);
    }

    public static void addToQueue(MessageObject m) {
        LTSession s = session();
        if (s != null && m != null) {
            ArrayList<MessageObject> l = new ArrayList<>();
            l.add(m);
            s.addToQueue(l);
        }
    }

    // ------------------------------------------------------------------ Chat ids (Bot API format on the wire)

    /** Bot API style id of the chat a message lives in: users as is, basic groups -id, channels -100id. */
    static String chatIdOf(MessageObject m) {
        TLRPC.Peer p = m.messageOwner.peer_id;
        if (p != null && p.channel_id != 0) {
            return String.valueOf(-1000000000000L - p.channel_id);
        }
        if (p != null && p.chat_id != 0) {
            return String.valueOf(-p.chat_id);
        }
        return String.valueOf(m.getDialogId());
    }

    static String chatIdOfDialog(int account, long did) {
        if (did >= 0) {
            return String.valueOf(did);
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-did);
        if (ChatObject.isChannel(chat)) {
            return String.valueOf(-1000000000000L + did);
        }
        return String.valueOf(did);
    }

    static long dialogIdFromChatId(String chatId) {
        try {
            long v = Long.parseLong(chatId);
            if (v < -1000000000000L) {
                return -(-v - 1000000000000L);
            }
            return v;
        } catch (Exception e) {
            return 0;
        }
    }

    static boolean isChannelChatId(String chatId) {
        try {
            return Long.parseLong(chatId) < -1000000000000L;
        } catch (Exception e) {
            return false;
        }
    }
}
