package org.telegram.tunegram;

/**
 * JNI wrapper around the Listen Together session core (core/include/tunegram/lt_core.h).
 *
 * The core does no I/O: the caller supplies a monotonic "now" (SystemClock.elapsedRealtime)
 * on every call, owns the WebSocket and the timers, and drains events with {@link #poll}
 * after every call. Not thread-safe: use one thread (Tunegram uses the UI thread).
 */
public final class ListenTogetherCore {

    public static final int LT_OK = 0;
    public static final int LT_ERR_INVALID = -1;
    public static final int LT_ERR_STATE = -2;
    public static final int LT_ERR_NOOP = -3;
    public static final int LT_ERR_FULL = -4;

    public static final int EV_NONE = 0;
    public static final int EV_SEND = 1;
    public static final int EV_CONNECT = 2;
    public static final int EV_DISCONNECT = 3;
    public static final int EV_PLAYER_LOAD = 10;
    public static final int EV_PLAYER_PLAY = 11;
    public static final int EV_PLAYER_PAUSE = 12;
    public static final int EV_PLAYER_SEEK = 13;
    public static final int EV_PLAYER_STOP = 14;
    public static final int EV_PLAYER_PRELOAD = 15;
    public static final int EV_PLAYER_QUERY = 16;
    public static final int EV_STATE_CHANGED = 20;
    public static final int EV_ERROR = 21;

    public static final int REPEAT_OFF = 0;
    public static final int REPEAT_ALL = 1;
    public static final int REPEAT_ONE = 2;

    public static final int INTERRUPT_CALL = 1;
    public static final int INTERRUPT_OTHER_AUDIO = 2;

    /** One output event. Filled by {@link #poll}; field names are read by the native bridge. */
    public static final class Event {
        public int type;
        public String data;
        public String code;
        public boolean fatal;
        public String itemId;
        public long posMs;
        public long refMs;
        public String chatId;
        public long msgId;
        public String docId;
        public String title;
        public String performer;
        public long durationMs;
        public String chatUsername;
    }

    /** Current derived playback. Filled by {@link #playback}. */
    public static final class Playback {
        public String itemId;
        public long posMs;
        public boolean playing;
        public long serverTimeMs;
    }

    /** A queue entry to insert. */
    public static final class Entry {
        public String itemId;
        public String chatId;
        public long msgId;
        public String docId;
        public String title;
        public String performer;
        public long durationMs;
        public String chatUsername;
    }

    private static final boolean available;

    static {
        boolean ok;
        try {
            System.loadLibrary("tunegram_lt");
            ok = true;
        } catch (Throwable e) {
            ok = false;
        }
        available = ok;
    }

    public static boolean isAvailable() {
        return available;
    }

    public static String version() {
        return available ? nativeVersion() : null;
    }

    private long ptr;

    private ListenTogetherCore(long ptr) {
        this.ptr = ptr;
    }

    /** @return a new core, or null if the library is missing or the config is invalid. */
    public static ListenTogetherCore create(String deviceId, String token, long seed) {
        if (!available) {
            return null;
        }
        long p = nativeCreate(deviceId, token, seed);
        return p == 0 ? null : new ListenTogetherCore(p);
    }

    public void destroy() {
        if (ptr != 0) {
            nativeDestroy(ptr);
            ptr = 0;
        }
    }

    public boolean isDestroyed() {
        return ptr == 0;
    }

    public void start(long now) { if (ptr != 0) nativeStart(ptr, now); }
    public void onOpen(long now) { if (ptr != 0) nativeOnOpen(ptr, now); }
    public void onClose(long now, int code) { if (ptr != 0) nativeOnClose(ptr, now, code); }
    public void onMessage(long now, byte[] utf8) { if (ptr != 0) nativeOnMessage(ptr, now, utf8); }
    public void tick(long now) { if (ptr != 0) nativeTick(ptr, now); }
    public long nextTimeout() { return ptr != 0 ? nativeNextTimeout(ptr) : -1; }
    public void setToken(long now, String token) { if (ptr != 0) nativeSetToken(ptr, now, token); }

    public void playerReady(long now, String item) { if (ptr != 0) nativePlayerReady(ptr, now, item); }
    public void playerStarted(long now, String item, long pos) { if (ptr != 0) nativePlayerStarted(ptr, now, item, pos); }
    public void playerPosition(long now, String item, long pos, boolean playing) { if (ptr != 0) nativePlayerPosition(ptr, now, item, pos, playing); }
    public void playerEnded(long now, String item) { if (ptr != 0) nativePlayerEnded(ptr, now, item); }
    public void playerBuffering(long now, String item, boolean on) { if (ptr != 0) nativePlayerBuffering(ptr, now, item, on); }
    public void playerFailed(long now, String item) { if (ptr != 0) nativePlayerFailed(ptr, now, item); }

    public int play(long now) { return ptr != 0 ? nativePlay(ptr, now) : LT_ERR_STATE; }
    public int pause(long now) { return ptr != 0 ? nativePause(ptr, now) : LT_ERR_STATE; }
    public int seek(long now, long pos) { return ptr != 0 ? nativeSeek(ptr, now, pos) : LT_ERR_STATE; }
    public int next(long now) { return ptr != 0 ? nativeNext(ptr, now) : LT_ERR_STATE; }
    public int previous(long now) { return ptr != 0 ? nativePrevious(ptr, now) : LT_ERR_STATE; }
    public int jump(long now, String item) { return ptr != 0 ? nativeJump(ptr, now, item) : LT_ERR_STATE; }

    /** @param after item id to insert after, or null for the head. */
    public int insert(long now, String after, Entry[] entries, String[] outIdsJson) {
        if (ptr == 0 || entries == null || entries.length == 0) {
            return LT_ERR_STATE;
        }
        int n = entries.length;
        String[] ids = new String[n], chats = new String[n], docs = new String[n], titles = new String[n], perfs = new String[n], users = new String[n];
        long[] mids = new long[n], durs = new long[n];
        for (int i = 0; i < n; i++) {
            Entry e = entries[i];
            ids[i] = e.itemId;
            chats[i] = e.chatId;
            mids[i] = e.msgId;
            docs[i] = e.docId;
            titles[i] = e.title;
            perfs[i] = e.performer;
            durs[i] = e.durationMs;
            users[i] = e.chatUsername;
        }
        return nativeInsert(ptr, now, after, ids, chats, mids, docs, titles, perfs, durs, users, outIdsJson);
    }

    public int remove(long now, String[] items) { return ptr != 0 ? nativeRemove(ptr, now, items) : LT_ERR_STATE; }
    public int move(long now, String item, String after) { return ptr != 0 ? nativeMove(ptr, now, item, after) : LT_ERR_STATE; }
    public int setRepeat(long now, int mode) { return ptr != 0 ? nativeSetRepeat(ptr, now, mode) : LT_ERR_STATE; }
    public int setShuffle(long now, boolean on) { return ptr != 0 ? nativeSetShuffle(ptr, now, on) : LT_ERR_STATE; }
    public int kick(long now, String userId) { return ptr != 0 ? nativeKick(ptr, now, userId) : LT_ERR_STATE; }
    public int endSession(long now) { return ptr != 0 ? nativeEndSession(ptr, now) : LT_ERR_STATE; }
    public int leave(long now) { return ptr != 0 ? nativeLeave(ptr, now) : LT_ERR_STATE; }
    public void interruptionBegan(long now, int reason) { if (ptr != 0) nativeInterruptionBegan(ptr, now, reason); }
    public void interruptionEnded(long now) { if (ptr != 0) nativeInterruptionEnded(ptr, now); }
    public void catchUp(long now) { if (ptr != 0) nativeCatchUp(ptr, now); }

    public boolean poll(Event out) { return ptr != 0 && nativePoll(ptr, out); }
    public String stateJson(long now) { return ptr != 0 ? nativeStateJson(ptr, now) : "{}"; }
    public void playback(long now, Playback out) { if (ptr != 0) nativePlayback(ptr, now, out); }
    public long serverTime(long now) { return ptr != 0 ? nativeServerTime(ptr, now) : now; }
    public long clockOffset() { return ptr != 0 ? nativeClockOffset(ptr) : 0; }
    public long rev() { return ptr != 0 ? nativeRev(ptr) : 0; }

    private static native String nativeVersion();
    private static native long nativeCreate(String deviceId, String token, long seed);
    private static native void nativeDestroy(long ptr);
    private static native void nativeStart(long ptr, long now);
    private static native void nativeOnOpen(long ptr, long now);
    private static native void nativeOnClose(long ptr, long now, int code);
    private static native void nativeOnMessage(long ptr, long now, byte[] data);
    private static native void nativeTick(long ptr, long now);
    private static native long nativeNextTimeout(long ptr);
    private static native void nativeSetToken(long ptr, long now, String token);
    private static native void nativePlayerReady(long ptr, long now, String item);
    private static native void nativePlayerStarted(long ptr, long now, String item, long pos);
    private static native void nativePlayerPosition(long ptr, long now, String item, long pos, boolean playing);
    private static native void nativePlayerEnded(long ptr, long now, String item);
    private static native void nativePlayerBuffering(long ptr, long now, String item, boolean on);
    private static native void nativePlayerFailed(long ptr, long now, String item);
    private static native int nativePlay(long ptr, long now);
    private static native int nativePause(long ptr, long now);
    private static native int nativeSeek(long ptr, long now, long pos);
    private static native int nativeNext(long ptr, long now);
    private static native int nativePrevious(long ptr, long now);
    private static native int nativeJump(long ptr, long now, String item);
    private static native int nativeInsert(long ptr, long now, String after, String[] itemIds, String[] chatIds, long[] msgIds, String[] docIds, String[] titles, String[] performers, long[] durations, String[] usernames, String[] outIds);
    private static native int nativeRemove(long ptr, long now, String[] itemIds);
    private static native int nativeMove(long ptr, long now, String item, String after);
    private static native int nativeSetRepeat(long ptr, long now, int mode);
    private static native int nativeSetShuffle(long ptr, long now, boolean on);
    private static native int nativeKick(long ptr, long now, String userId);
    private static native int nativeEndSession(long ptr, long now);
    private static native int nativeLeave(long ptr, long now);
    private static native void nativeInterruptionBegan(long ptr, long now, int reason);
    private static native void nativeInterruptionEnded(long ptr, long now);
    private static native void nativeCatchUp(long ptr, long now);
    private static native boolean nativePoll(long ptr, Event out);
    private static native String nativeStateJson(long ptr, long now);
    private static native void nativePlayback(long ptr, long now, Playback out);
    private static native long nativeServerTime(long ptr, long now);
    private static native long nativeClockOffset(long ptr);
    private static native long nativeRev(long ptr);
}
