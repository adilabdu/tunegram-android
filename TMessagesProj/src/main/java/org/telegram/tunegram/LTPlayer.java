package org.telegram.tunegram;

import androidx.media3.exoplayer.ExoPlayer;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;

/**
 * Player adapter: applies the core's player events to Telegram's MediaController (one item
 * at a time) and reports ready / started / position / buffering / ended / failed back.
 * Every MediaController call made here runs with {@link LT#applying} set, so the command
 * hooks let it through and nothing is re-broadcast (the CastSync ignorePlayerUpdate pattern).
 */
final class LTPlayer {

    private static final long SEEK_TOLERANCE_MS = 80;

    private final LTSession s;
    private String item;
    private MessageObject msg;
    private boolean awaitingReady;
    private boolean awaitingStart;
    private boolean buffering;
    private int loadGen;
    private long lastLocalCommand;
    // Seeking while playing costs a re-buffer (a range fetch when streaming). Lead each such seek by
    // the measured cost, so the player lands on the live position instead of trailing it by the
    // buffering time (which would otherwise trigger the next correction, and so on).
    private long seekIssuedAt = -1;
    private long seekLeadMs = 0;

    LTPlayer(LTSession s) {
        this.s = s;
    }

    MessageObject loadedMessage() {
        return msg;
    }

    String loadedItem() {
        return item;
    }

    void markLocalCommand() {
        lastLocalCommand = LTSession.now();
    }

    boolean isLocalCommandRecent() {
        return LTSession.now() - lastLocalCommand < 2000;
    }

    static boolean same(MessageObject a, MessageObject b) {
        return a != null && b != null && a.getDialogId() == b.getDialogId() && a.getId() == b.getId();
    }

    boolean isLoading(MessageObject m) {
        return awaitingReady && same(m, msg);
    }

    private static boolean playerHas(MessageObject m) {
        MediaController mc = MediaController.getInstance();
        MessageObject p = mc.getPlayingMessageObject();
        return same(p, m) && mc.getProgressMs(p) >= 0;
    }

    private static MessageObject playing() {
        return MediaController.getInstance().getPlayingMessageObject();
    }

    // ------------------------------------------------------------------ core → player

    void onLoad(LTModel.Item it) {
        final String id = it.itemId;
        LTModel.Item full = s.model.item(id);
        if (full != null) {
            it = full;
        }
        item = id;
        msg = null;
        seekIssuedAt = -1;
        awaitingReady = true;
        awaitingStart = false;
        buffering = false;
        final int gen = ++loadGen;
        s.resolver.resolve(it, m -> {
            if (gen != loadGen || !s.isActive()) {
                return;
            }
            if (m == null) {
                awaitingReady = false;
                s.call(() -> s.core.playerFailed(LTSession.now(), id));
                return;
            }
            MediaController mc = MediaController.getInstance();
            s.takePlaylist();
            if (playerHas(m)) {
                // Already in the player (the creator's current track, or a re-LOAD): no reload.
                msg = playing();
                s.resolver.remember(msg);
                s.syncPlaylist();
                if (LT.lastAudioIs(msg, ExoPlayer.STATE_READY) || LT.lastAudioIs(msg, ExoPlayer.STATE_ENDED)) {
                    awaitingReady = false;
                    { LTSession.log("player: ready " + id); s.call(() -> s.core.playerReady(LTSession.now(), id)); }
                }
                return;
            }
            msg = m;
            s.syncPlaylist();
            prepare(m);
            if (!playerHas(m) && !(mc.isDownloadingCurrentMessage() && same(playing(), m))) {
                awaitingReady = false;
                s.call(() -> s.core.playerFailed(LTSession.now(), id));
            }
        });
    }

    /** Prepare paused: ExoPlayer won't render before READY, and playWhenReady is false again by then. */
    private void prepare(MessageObject m) {
        LTSession.log("player: prepare paused msg=" + m.getId());
        MediaController mc = MediaController.getInstance();
        LT.applying = true;
        try {
            m.audioProgress = 0;
            m.audioProgressSec = 0;
            mc.playMessage(m);
            mc.pauseMessage(m, false);
        } finally {
            LT.applying = false;
        }
    }

    /** Seek and refresh the progress shown in the player and bubbles (upstream only refreshes it while playing). */
    private static void seek(MediaController mc, MessageObject m, long pos) {
        mc.seekToProgressMs(m, pos);
        double dur = m.getDuration();
        if (dur > 0) {
            m.audioProgress = (float) Math.max(0, Math.min(1, pos / (dur * 1000)));
            m.audioProgressSec = (int) (pos / 1000);
            org.telegram.messenger.NotificationCenter.getInstance(m.currentAccount).postNotificationName(
                    org.telegram.messenger.NotificationCenter.messagePlayingProgressDidChanged, m.getId(), m.audioProgress);
        }
    }

    /** Upstream re-entered playMessage for the item we are preparing (download finished). */
    void reapplyLoad(MessageObject m) {
        prepare(m);
    }

    void onPlay(String itemId, long pos, long ref) {
        if (itemId == null || !itemId.equals(item) || msg == null) {
            return;
        }
        MediaController mc = MediaController.getInstance();
        long target = pos + Math.max(0, LTSession.now() - ref);
        boolean reportNow = false;
        LT.applying = true;
        try {
            if (!playerHas(msg)) {
                mc.playMessage(msg);
                mc.pauseMessage(msg, false);
            }
            long cur = mc.getProgressMs(msg);
            if (cur < 0 || Math.abs(cur - target) > SEEK_TOLERANCE_MS) {
                seek(mc, msg, target + seekLeadMs);
                seekIssuedAt = LTSession.now();
            }
            if (mc.isMessagePaused()) {
                awaitingStart = true;
                mc.playMessage(msg);
            } else if (LT.lastAudioIs(msg, ExoPlayer.STATE_READY) && LT.lastAudioPlayWhenReady) {
                awaitingStart = false;
                reportNow = true;
            } else {
                awaitingStart = true;
            }
        } finally {
            LT.applying = false;
        }
        if (reportNow) {
            final String id = item;
            final long p = mc.getProgressMs(msg);
            { LTSession.log("player: started " + id + " at " + p); s.call(() -> s.core.playerStarted(LTSession.now(), id, p)); }
        }
    }

    void onPause(String itemId, long pos) {
        if (itemId == null || !itemId.equals(item) || msg == null) {
            return;
        }
        awaitingStart = false;
        seekIssuedAt = -1;
        if (!playerHas(msg)) {
            return;
        }
        MediaController mc = MediaController.getInstance();
        LT.applying = true;
        try {
            if (!mc.isMessagePaused()) {
                mc.pauseMessage(msg, false);
            }
            long cur = mc.getProgressMs(msg);
            if (cur < 0 || Math.abs(cur - pos) > SEEK_TOLERANCE_MS) {
                seek(mc, msg, pos);
            }
        } finally {
            LT.applying = false;
        }
    }

    void onSeek(String itemId, long pos, long ref) {
        if (itemId == null || !itemId.equals(item) || msg == null || !playerHas(msg)) {
            return;
        }
        MediaController mc = MediaController.getInstance();
        boolean playingNow = !mc.isMessagePaused();
        long target = pos + (playingNow ? Math.max(0, LTSession.now() - ref) + seekLeadMs : 0);
        if (playingNow) {
            seekIssuedAt = LTSession.now();
        }
        LT.applying = true;
        try {
            seek(mc, msg, target);
        } finally {
            LT.applying = false;
        }
    }

    void onStop() {
        loadGen++;
        item = null;
        awaitingReady = false;
        awaitingStart = false;
        MessageObject m = msg;
        msg = null;
        if (m != null && playerHas(m)) {
            LT.applying = true;
            try {
                MediaController.getInstance().cleanupPlayer(true, true);
            } finally {
                LT.applying = false;
            }
        }
    }

    void onPreload(LTModel.Item it) {
        s.resolver.resolve(it, m -> {
            if (m == null || m.getDocument() == null || !s.isActive()) {
                return;
            }
            FileLoader fl = FileLoader.getInstance(m.currentAccount);
            if (!fl.getPathToMessage(m.messageOwner).exists()) {
                fl.loadFile(m.getDocument(), m, FileLoader.PRIORITY_LOW, 0);
            }
        });
    }

    void onQuery() {
        if (item == null || msg == null || !playerHas(msg)) {
            return;
        }
        MediaController mc = MediaController.getInstance();
        final String id = item;
        final long pos = mc.getProgressMs(msg);
        final boolean playingNow = !mc.isMessagePaused() && LT.lastAudioIs(msg, ExoPlayer.STATE_READY);
        if (LTSession.DEBUG) {
            ListenTogetherCore.Playback tl = new ListenTogetherCore.Playback();
            s.core.playback(LTSession.now(), tl);
            LTSession.log("query: player=" + pos + " playing=" + playingNow + " timeline=" + tl.posMs + " diff=" + (pos - tl.posMs) + " state=" + LT.lastAudioState);
        }
        AndroidUtilities.runOnUIThread(() -> s.call(() -> s.core.playerPosition(LTSession.now(), id, pos, playingNow)));
    }

    /** Before other audio takes the (single) player: the core forgets the item and reloads it on rejoin. */
    void prepareForOtherAudio() {
        loadGen++;
        item = null;
        awaitingReady = false;
        awaitingStart = false;
        buffering = false;
    }

    void release(boolean ownedPlaylist) {
        loadGen++;
        MessageObject m = msg;
        item = null;
        msg = null;
        if (ownedPlaylist && m != null && playerHas(m)) {
            LT.applying = true;
            try {
                MediaController.getInstance().cleanupPlayer(true, true);
            } finally {
                LT.applying = false;
            }
        }
    }

    // ------------------------------------------------------------------ player → core (from MediaController hooks)

    void onAudioState(MessageObject m, boolean playWhenReady, int state) {
        if (!same(m, msg) || item == null || !s.isActive()) {
            return;
        }
        final String id = item;
        if (state == ExoPlayer.STATE_READY) {
            if (playWhenReady && seekIssuedAt >= 0) {
                long cost = Math.min(1500, LTSession.now() - seekIssuedAt);
                seekLeadMs = (seekLeadMs + cost) / 2;
                seekIssuedAt = -1;
                if (LTSession.DEBUG) LTSession.log("player: seek cost " + cost + " ms, lead now " + seekLeadMs);
            }
            if (awaitingReady) {
                awaitingReady = false;
                { LTSession.log("player: ready " + id); s.call(() -> s.core.playerReady(LTSession.now(), id)); }
            }
            if (buffering) {
                buffering = false;
                s.call(() -> s.core.playerBuffering(LTSession.now(), id, false));
            }
            if (playWhenReady && awaitingStart) {
                awaitingStart = false;
                final long pos = MediaController.getInstance().getProgressMs(msg);
                { LTSession.log("player: started " + id + " at " + pos); s.call(() -> s.core.playerStarted(LTSession.now(), id, pos)); }
            }
        } else if (state == ExoPlayer.STATE_BUFFERING) {
            if (LTSession.DEBUG) LTSession.log("player: buffering pwr=" + playWhenReady);
            if (!awaitingReady && playWhenReady && !buffering) {
                buffering = true;
                s.call(() -> s.core.playerBuffering(LTSession.now(), id, true));
            }
        }
    }

    boolean onEnded(MessageObject m) {
        if (same(m, msg) && item != null) {
            final String id = item;
            awaitingStart = false;
            LTSession.log("player: ended " + id); AndroidUtilities.runOnUIThread(() -> s.call(() -> s.core.playerEnded(LTSession.now(), id)));
            return true;
        }
        if (msg == null || !same(m, msg)) {
            // Other audio (voice message, another song) finished during the session: finish it
            // the upstream way (next unread voice message, if any), then rejoin automatically.
            MediaController mc = MediaController.getInstance();
            LT.applying = true;
            try {
                mc.cleanupPlayer(true, false, m.isVoice(), false);
            } finally {
                LT.applying = false;
            }
            if (mc.getPlayingMessageObject() == null) {
                AndroidUtilities.runOnUIThread(s::otherAudioEnded);
            }
            return true;
        }
        return false;
    }

    void onError(MessageObject m) {
        if (same(m, msg) && item != null) {
            final String id = item;
            awaitingReady = false;
            awaitingStart = false;
            AndroidUtilities.runOnUIThread(() -> s.call(() -> s.core.playerFailed(LTSession.now(), id)));
        }
    }
}
