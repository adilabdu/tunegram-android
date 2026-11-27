package org.telegram.tunegram;

import android.app.Activity;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.text.TextUtils;

import com.neovisionaries.ws.client.WebSocket;
import com.neovisionaries.ws.client.WebSocketAdapter;
import com.neovisionaries.ws.client.WebSocketException;
import com.neovisionaries.ws.client.WebSocketFactory;
import com.neovisionaries.ws.client.WebSocketFrame;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * One Listen Together session on this device: owns the core, the WebSocket and the timers
 * (the core does no I/O), mirrors the replicated state into the upstream player and UI, and
 * turns intercepted user commands into core commands. Everything runs on the UI thread.
 */
public final class LTSession {

    static LTSession current;

    final int account;
    final String sessionId;
    final String wsPath;
    final long hostDialogId;
    final String hostChatId;
    LTApi.Auth auth;
    ListenTogetherCore core;
    final LTResolver resolver;
    final LTPlayer player;
    LTModel model = new LTModel();

    private WebSocket ws;
    private int wsGen;
    private boolean pumping;
    private boolean stateDirty;
    private boolean tornDown;
    private boolean leaving;
    private final ListenTogetherCore.Event ev = new ListenTogetherCore.Event();
    private final ListenTogetherCore.Playback pb = new ListenTogetherCore.Playback();
    private final Runnable tickRunnable = this::onTick;
    private Runnable onLiveOnce;
    private boolean playlistIsOurs;
    private java.util.IdentityHashMap<MessageObject, String> playlistItemIds = new java.util.IdentityHashMap<>();
    private final java.util.HashMap<String, MessageObject> clones = new java.util.HashMap<>();
    private final HashSet<String> knownItems = new HashSet<>();
    private boolean knownItemsSeeded;
    private String lastNowItem;

    static long now() {
        return SystemClock.elapsedRealtime();
    }

    private LTSession(int account, String sessionId, String wsPath, long hostDialogId, String hostChatId, LTApi.Auth auth) {
        this.account = account;
        this.sessionId = sessionId;
        this.wsPath = wsPath;
        this.hostDialogId = hostDialogId;
        this.hostChatId = hostChatId;
        this.auth = auth;
        this.resolver = new LTResolver(account);
        this.player = new LTPlayer(this);
    }

    boolean isActive() {
        return core != null && !tornDown;
    }

    boolean isCreator() {
        return !TextUtils.isEmpty(model.userId) && model.userId.equals(model.creator);
    }

    String myUserId() {
        return auth != null ? auth.userId : "";
    }

    boolean ownsPlaylist() {
        return playlistIsOurs;
    }

    // ================================================================== start / join

    static String deviceId() {
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("tunegram", 0);
        String id = p.getString("lt_device_id", null);
        if (id == null) {
            String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
            SecureRandom r = new SecureRandom();
            StringBuilder sb = new StringBuilder("a");
            for (int i = 0; i < 12; i++) {
                sb.append(alphabet.charAt(r.nextInt(alphabet.length())));
            }
            id = sb.toString();
            p.edit().putString("lt_device_id", id).apply();
        }
        return id;
    }

    /** "Listen Together" from the player: the chat the track plays from becomes the host chat. */
    static void startFromPlayer(Activity activity, MessageObject playing) {
        if (current != null && current.isActive()) {
            LTUi.openPeople(activity);
            return;
        }
        if (!ListenTogetherCore.isAvailable()) {
            LTUi.toast("Listen Together isn't available on this device");
            return;
        }
        if (playing == null || !playing.isMusic() || playing.getId() <= 0 || playing.getDialogId() == 0) {
            LTUi.toast("Play a song from a chat to start Listen Together");
            return;
        }
        final int account = playing.currentAccount;
        final long did = playing.getDialogId();
        final String chatId = LT.chatIdOfDialog(account, did);
        final ArrayList<MessageObject> initial = initialQueue(playing);
        LTUi.toast("Starting Listen Together…");
        LTApi.auth(account, false, (auth, err) -> {
            if (auth == null) {
                LTUi.toast("Couldn't sign in to Listen Together (" + err + ")");
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("host_chat_id", chatId);
                String title = chatTitle(account, did);
                if (title.length() > 200) {
                    title = title.substring(0, 200);
                }
                body.put("title", title);
            } catch (Exception ignore) {
            }
            LTApi.post("/v1/sessions", auth.token, body, (res, err2) -> {
                if (res == null) {
                    LTUi.toast("Couldn't start Listen Together (" + err2 + ")");
                    return;
                }
                LTSession s = new LTSession(account, res.optString("session_id"), res.optString("ws_path"), did, chatId, auth);
                log("session created host=" + chatId + " initial=" + initial.size() + " user=" + auth.userId);
                current = s;
                for (MessageObject m : initial) {
                    s.resolver.remember(m);
                }
                s.onLiveOnce = () -> {
                    s.seedQueue(initial, playing);
                    s.sendInvite();
                };
                s.startCore();
            });
        });
    }

    /** Tapped an invite link (intercepted in LaunchActivity). */
    static void join(Activity activity, int account, String inviteToken) {
        if (!ListenTogetherCore.isAvailable()) {
            LTUi.toast("Listen Together isn't available on this device");
            return;
        }
        if (current != null && current.isActive()) {
            String sid = sessionIdOfInvite(inviteToken);
            if (sid != null && sid.equals(current.sessionId)) {
                LTUi.openPlayer(activity);
                return;
            }
            current.leave();
            current.teardown(null);
        }
        LTUi.toast("Joining Listen Together…");
        LTApi.auth(account, false, (auth, err) -> {
            if (auth == null) {
                LTUi.toast("Couldn't sign in to Listen Together (" + err + ")");
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("invite_token", inviteToken);
            } catch (Exception ignore) {
            }
            LTApi.post("/v1/invites/redeem", auth.token, body, (res, err2) -> {
                if (res == null) {
                    LTUi.toast(redeemError(err2));
                    return;
                }
                String hostChatId = res.optString("host_chat_id");
                long did = LT.dialogIdFromChatId(hostChatId);
                LTSession s = new LTSession(account, res.optString("session_id"), res.optString("ws_path"), did, hostChatId, auth);
                log("invite redeemed host=" + hostChatId + " user=" + auth.userId);
                current = s;
                s.startCore();
                LTUi.onJoined(activity, s);
            });
        });
    }

    private static String redeemError(String code) {
        if ("invite_used".equals(code)) return "This invite was already used. Ask for a new one.";
        if ("invite_expired".equals(code)) return "This invite has expired. Ask for a new one.";
        if ("invite_invalid".equals(code)) return "This invite link isn't valid.";
        if ("session_full".equals(code)) return "This Listen Together session is full.";
        if ("session_ended".equals(code)) return "This Listen Together session has ended.";
        if ("kicked".equals(code)) return "You were removed from this session.";
        return "Couldn't join Listen Together (" + code + ")";
    }

    private static String sessionIdOfInvite(String token) {
        try {
            byte[] raw = android.util.Base64.decode(token, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
            if (raw.length != 32) return null;
            byte[] sid = new byte[16];
            System.arraycopy(raw, 0, sid, 0, 16);
            return android.util.Base64.encodeToString(sid, android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return null;
        }
    }

    static String chatTitle(int account, long did) {
        if (did > 0) {
            TLRPC.User u = MessagesController.getInstance(account).getUser(did);
            return u != null ? (u.first_name != null ? u.first_name : "") : "";
        }
        TLRPC.Chat c = MessagesController.getInstance(account).getChat(-did);
        return c != null && c.title != null ? c.title : "";
    }

    /** The current track and the next tracks of the same chat in the player's order (PLAN §2.1, up to 200). */
    static ArrayList<MessageObject> initialQueue(MessageObject playing) {
        ArrayList<MessageObject> out = new ArrayList<>();
        out.add(playing);
        MediaController mc = MediaController.getInstance();
        ArrayList<MessageObject> pl = new ArrayList<>(mc.getPlaylist());
        int idx = -1;
        for (int i = 0; i < pl.size(); i++) {
            MessageObject m = pl.get(i);
            if (m == playing || (m.getDialogId() == playing.getDialogId() && m.getId() == playing.getId())) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return out;
        }
        boolean reversed = mc.getMusicList() != null ? !SharedConfig.playOrderReversed : SharedConfig.playOrderReversed;
        int dir = reversed ? 1 : -1;
        for (int i = idx + dir; i >= 0 && i < pl.size() && out.size() < 200; i += dir) {
            MessageObject m = pl.get(i);
            if (m != null && m.isMusic() && m.getId() > 0 && m.getDialogId() == playing.getDialogId() && m.getDocument() != null) {
                out.add(m);
            }
        }
        return out;
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences("tunegram", 0);
    }

    private void save() {
        prefs().edit()
                .putInt("lt_account", account)
                .putString("lt_session_id", sessionId)
                .putString("lt_ws_path", wsPath)
                .putString("lt_host_chat_id", hostChatId)
                .putLong("lt_saved_at", System.currentTimeMillis())
                .apply();
    }

    private static void clearSaved() {
        prefs().edit().remove("lt_session_id").remove("lt_ws_path").remove("lt_host_chat_id").remove("lt_account").remove("lt_saved_at").apply();
    }

    /** Rejoin after the process was killed (app update, OOM): we are already a member, so just reconnect. */
    static void resumeSaved(Activity activity) {
        if (current != null || !ListenTogetherCore.isAvailable()) {
            return;
        }
        SharedPreferences p = prefs();
        String sid = p.getString("lt_session_id", null);
        String ws = p.getString("lt_ws_path", null);
        String host = p.getString("lt_host_chat_id", null);
        int account = p.getInt("lt_account", -1);
        long savedAt = p.getLong("lt_saved_at", 0);
        if (sid == null || ws == null || host == null || account < 0 || account >= UserConfig.MAX_ACCOUNT_COUNT
                || !UserConfig.getInstance(account).isClientActivated() || System.currentTimeMillis() - savedAt > 6 * 3600 * 1000L) {
            if (sid != null) {
                clearSaved();
            }
            return;
        }
        log("resuming saved session");
        LTApi.auth(account, false, (auth, err) -> {
            if (auth == null || current != null) {
                return;
            }
            LTSession s = new LTSession(account, sid, ws, LT.dialogIdFromChatId(host), host, auth);
            current = s;
            s.startCore();
            toast("Rejoined Listen Together");
        });
    }

    private static void toast(String t) {
        LTUi.toast(t);
    }

    private void startCore() {
        save();
        core = ListenTogetherCore.create(deviceId(), auth.token, new SecureRandom().nextLong());
        if (core == null) {
            LTUi.toast("Listen Together couldn't start");
            current = null;
            return;
        }
        core.start(now());
        pump();
        LTUi.onSessionChanged();
    }

    // ================================================================== core plumbing

    /** Run a core call, then drain its events. */
    void call(Runnable r) {
        if (core == null) {
            return;
        }
        r.run();
        pump();
    }

    void pump() {
        if (core == null || pumping) {
            return;
        }
        pumping = true;
        try {
            while (core != null && core.poll(ev)) {
                handle(ev);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        } finally {
            pumping = false;
        }
        if (core == null) {
            return;
        }
        if (stateDirty) {
            stateDirty = false;
            refreshModel();
        }
        scheduleTick();
    }

    private void scheduleTick() {
        AndroidUtilities.cancelRunOnUIThread(tickRunnable);
        if (core == null) {
            return;
        }
        long t = core.nextTimeout();
        if (t >= 0) {
            AndroidUtilities.runOnUIThread(tickRunnable, Math.max(0, t - now()));
        }
    }

    private void onTick() {
        if (core == null) {
            return;
        }
        core.tick(now());
        pump();
    }

    static final boolean DEBUG = true;

    static void log(String msg) {
        android.util.Log.i("Tunegram", msg);
    }

    private void handle(ListenTogetherCore.Event e) {
        if (e.type != ListenTogetherCore.EV_SEND && e.type != ListenTogetherCore.EV_STATE_CHANGED && e.type != ListenTogetherCore.EV_PLAYER_QUERY) {
            log("core event " + e.type + " item=" + e.itemId + " pos=" + e.posMs + (e.code != null && !e.code.isEmpty() ? " code=" + e.code : ""));
        }
        switch (e.type) {
            case ListenTogetherCore.EV_SEND:
                if (ws != null) {
                    ws.sendText(e.data);
                }
                break;
            case ListenTogetherCore.EV_CONNECT:
                openSocket();
                break;
            case ListenTogetherCore.EV_DISCONNECT:
                closeSocket();
                break;
            case ListenTogetherCore.EV_PLAYER_LOAD:
                player.onLoad(itemOf(e));
                break;
            case ListenTogetherCore.EV_PLAYER_PLAY:
                player.onPlay(e.itemId, e.posMs, e.refMs);
                break;
            case ListenTogetherCore.EV_PLAYER_PAUSE:
                player.onPause(e.itemId, e.posMs);
                break;
            case ListenTogetherCore.EV_PLAYER_SEEK:
                player.onSeek(e.itemId, e.posMs, e.refMs);
                break;
            case ListenTogetherCore.EV_PLAYER_STOP:
                player.onStop();
                break;
            case ListenTogetherCore.EV_PLAYER_PRELOAD:
                player.onPreload(itemOf(e));
                break;
            case ListenTogetherCore.EV_PLAYER_QUERY:
                player.onQuery();
                break;
            case ListenTogetherCore.EV_STATE_CHANGED:
                stateDirty = true;
                break;
            case ListenTogetherCore.EV_ERROR:
                onCoreError(e.code, e.fatal, e.data);
                break;
        }
    }

    private static LTModel.Item itemOf(ListenTogetherCore.Event e) {
        LTModel.Item it = new LTModel.Item();
        it.itemId = e.itemId;
        it.chatId = e.chatId;
        it.chatUsername = e.chatUsername;
        it.msgId = e.msgId;
        it.docId = e.docId;
        it.title = e.title;
        it.performer = e.performer;
        it.durationMs = e.durationMs;
        return it;
    }

    private void onCoreError(String code, boolean fatal, String message) {
        log("core error " + code + " fatal=" + fatal + " " + message);
        if ("unauthorized".equals(code)) {
            LTApi.auth(account, true, (a, err) -> {
                if (a != null && core != null) {
                    auth = a;
                    call(() -> core.setToken(now(), a.token));
                }
            });
            return;
        }
        if ("item_unavailable".equals(code)) {
            LTUi.toast("This track isn't available on this device. Skipping it here.");
            return;
        }
        if (fatal) {
            String text;
            switch (code != null ? code : "") {
                case "session_ended": text = "Listen Together has ended"; break;
                case "kicked": text = "You were removed from Listen Together"; break;
                case "session_full": text = "This Listen Together session is full"; break;
                case "version_unsupported": text = "Update Tunegram to use Listen Together"; break;
                case "not_member": text = "You're not a member of this session"; break;
                case "not_found": text = "This Listen Together session no longer exists"; break;
                case "left": text = null; break;
                default: text = "Listen Together stopped (" + code + ")"; break;
            }
            final String t = text;
            AndroidUtilities.runOnUIThread(() -> teardown(t));
        }
    }

    // ================================================================== socket

    private void openSocket() {
        closeSocket();
        final int gen = ++wsGen;
        try {
            WebSocket s = new WebSocketFactory().setConnectionTimeout(10000).createSocket(LTApi.WS_BASE + wsPath);
            s.addHeader("User-Agent", "Tunegram-Android/1");
            s.addListener(new WebSocketAdapter() {
                @Override
                public void onConnected(WebSocket websocket, Map<String, List<String>> headers) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen == wsGen && core != null) {
                            call(() -> core.onOpen(now()));
                        }
                    });
                }

                @Override
                public void onTextMessage(WebSocket websocket, String text) {
                    final byte[] data = text.getBytes(StandardCharsets.UTF_8);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen == wsGen && core != null) {
                            call(() -> core.onMessage(now(), data));
                        }
                    });
                }

                @Override
                public void onDisconnected(WebSocket websocket, WebSocketFrame serverCloseFrame, WebSocketFrame clientCloseFrame, boolean closedByServer) {
                    final int code = serverCloseFrame != null ? serverCloseFrame.getCloseCode() : 1006;
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen == wsGen && core != null) {
                            ws = null;
                            call(() -> core.onClose(now(), code));
                        }
                    });
                }

                @Override
                public void onConnectError(WebSocket websocket, WebSocketException exception) {
                    AndroidUtilities.runOnUIThread(() -> {
                        if (gen == wsGen && core != null) {
                            ws = null;
                            call(() -> core.onClose(now(), 1006));
                        }
                    });
                }
            });
            ws = s;
            s.connectAsynchronously();
        } catch (Exception e) {
            FileLog.e(e);
            AndroidUtilities.runOnUIThread(() -> {
                if (gen == wsGen && core != null) {
                    call(() -> core.onClose(now(), 1006));
                }
            });
        }
    }

    private void closeSocket() {
        wsGen++;
        WebSocket s = ws;
        ws = null;
        if (s != null) {
            try {
                s.disconnect(1000);
            } catch (Exception ignore) {
            }
        }
    }

    // ================================================================== model → UI and player

    private void refreshModel() {
        LTModel old = model;
        model = LTModel.parse(core.stateJson(now()));
        if (!model.conn.equals(old.conn) || model.queue.size() != old.queue.size() || model.participants.size() != old.participants.size() || model.nowPlaying != old.nowPlaying || !TextUtils.equals(model.nowItemId, old.nowItemId)) {
            log("state conn=" + model.conn + " rev=" + model.rev + " queue=" + model.queue.size() + " participants=" + model.participants.size() + " now=" + model.nowItemId + " playing=" + model.nowPlaying + " pos=" + model.nowPosMs);
        }
        if (!old.isLive() && model.isLive() && onLiveOnce != null) {
            Runnable r = onLiveOnce;
            onLiveOnce = null;
            AndroidUtilities.runOnUIThread(r);
        }
        if ("closed".equals(model.conn) && !tornDown) {
            AndroidUtilities.runOnUIThread(() -> teardown(leaving ? null : "Listen Together has ended"));
        }
        resolver.prefetch(model.queue, this::syncPlaylist);
        syncPlaylist();
        announceChanges(old);
        LTUi.onSessionChanged();
    }

    /** Mirror the session queue into MediaController's playlist (explicit order) so the player list shows it. */
    void syncPlaylist() {
        if (!playlistIsOurs || core == null) {
            return;
        }
        if (LTUi.dragging) {
            return;
        }
        ArrayList<MessageObject> list = new ArrayList<>();
        java.util.IdentityHashMap<MessageObject, String> ids = new java.util.IdentityHashMap<>();
        MessageObject cur = player.loadedMessage();
        String curItem = player.loadedItem();
        if (cur != null && curItem != null && model.item(curItem) != null) {
            ids.put(cur, curItem); // the object in the player always maps to the current item
        }
        for (LTModel.Item it : model.queue) {
            MessageObject m = resolver.get(it);
            if (m == null) {
                continue;
            }
            if (cur != null && it.itemId.equals(curItem)) {
                list.add(cur);
                continue;
            }
            if (ids.containsKey(m)) {
                // The same track queued twice: each row needs its own object so rows map to items.
                MessageObject clone = clones.get(it.itemId);
                if (clone == null) {
                    clone = new MessageObject(account, m.messageOwner, false, true);
                    clones.put(it.itemId, clone);
                }
                m = clone;
            }
            ids.put(m, it.itemId);
            list.add(m);
        }
        if (cur != null && !ids.containsKey(cur)) {
            list.add(0, cur);
        }
        playlistItemIds = ids;
        MediaController.getInstance().setCustomPlaylist(list, cur);
        NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.moreMusicDidLoad, 0);
    }

    void takePlaylist() {
        playlistIsOurs = true;
    }

    private void announceChanges(LTModel old) {
        if (!knownItemsSeeded && model.isLive()) {
            knownItemsSeeded = true;
            for (LTModel.Item it : model.queue) {
                knownItems.add(it.itemId);
            }
            lastNowItem = model.nowItemId;
            return;
        }
        if (!knownItemsSeeded) {
            return;
        }
        String me = model.userId;
        for (LTModel.Item it : model.queue) {
            if (knownItems.add(it.itemId) && !TextUtils.isEmpty(it.addedBy) && !it.addedBy.equals(me)) {
                LTUi.toast(LTUi.shortName(this, it.addedBy) + " added " + it.title);
            }
        }
        if (model.nowItemId != null && !model.nowItemId.equals(lastNowItem) && lastNowItem != null) {
            LTModel.Item it = model.item(model.nowItemId);
            if (it != null && !player.isLocalCommandRecent()) {
                LTUi.nowPlaying(this, it);
            }
        }
        lastNowItem = model.nowItemId;
    }

    // ================================================================== creator setup

    private void seedQueue(List<MessageObject> initial, MessageObject playing) {
        if (core == null) {
            return;
        }
        ListenTogetherCore.Entry[] entries = new ListenTogetherCore.Entry[initial.size()];
        for (int i = 0; i < initial.size(); i++) {
            entries[i] = entryOf(initial.get(i));
        }
        MediaController mc = MediaController.getInstance();
        long pos = mc.getProgressMs(playing);
        boolean playingNow = mc.getPlayingMessageObject() == playing && !mc.isMessagePaused();
        takePlaylist();
        long t = now();
        String[] out = new String[1];
        int r = core.insert(t, null, entries, out);
        if (r != ListenTogetherCore.LT_OK) {
            FileLog.d("tunegram: seed insert failed " + r);
        }
        if (pos > 0) {
            core.seek(t, pos);
        }
        if (playingNow) {
            core.play(t);
        }
        player.markLocalCommand();
        pump();
    }

    ListenTogetherCore.Entry entryOf(MessageObject m) {
        ListenTogetherCore.Entry e = new ListenTogetherCore.Entry();
        e.chatId = LT.chatIdOf(m);
        e.msgId = m.getId();
        e.docId = m.getDocument() != null ? String.valueOf(m.getDocument().id) : "0";
        e.title = m.getMusicTitle();
        e.performer = m.getMusicAuthor();
        e.durationMs = Math.max(0, Math.round(m.getDuration() * 1000));
        if (m.getDialogId() != hostDialogId && m.messageOwner.peer_id != null && m.messageOwner.peer_id.channel_id != 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(m.messageOwner.peer_id.channel_id);
            String u = ChatObject.getPublicUsername(chat);
            if (u != null && u.matches("[A-Za-z0-9_]{1,32}")) {
                e.chatUsername = u;
            }
        }
        return e;
    }

    private void sendInvite() {
        if (auth == null || !isActive()) {
            return;
        }
        LTApi.post("/v1/sessions/" + sessionId + "/invites", auth.token, new JSONObject(), (res, err) -> {
            if (res == null) {
                LTUi.toast("Couldn't create an invite (" + err + ")");
                return;
            }
            String link = res.optString("link");
            if (TextUtils.isEmpty(link) || !isActive()) {
                return;
            }
            String text = "🎧 Listen Together with me\n" + link;
            log("invite created, posting it to the host chat");
            SendMessagesHelper.getInstance(account).sendMessage(SendMessagesHelper.SendMessageParams.of(
                    text, hostDialogId, null, null, null, true, null, null, null, true, 0, 0, null, false));
            LTUi.toast("Invite posted in " + chatTitle(account, hostDialogId));
        });
    }

    // ================================================================== commands from the UI

    boolean canQueueFrom(MessageObject m) {
        if (m.getDialogId() == hostDialogId) {
            return true;
        }
        if (m.messageOwner.peer_id != null && m.messageOwner.peer_id.channel_id != 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(m.messageOwner.peer_id.channel_id);
            return !TextUtils.isEmpty(ChatObject.getPublicUsername(chat)) && !ChatObject.isMegagroup(chat);
        }
        return false;
    }

    void addToQueue(ArrayList<MessageObject> messages) {
        if (core == null || messages.isEmpty()) {
            return;
        }
        ArrayList<ListenTogetherCore.Entry> es = new ArrayList<>();
        for (MessageObject m : messages) {
            if (m.isMusic() && m.getDocument() != null && canQueueFrom(m)) {
                es.add(entryOf(m));
                resolver.remember(m);
            }
        }
        if (es.isEmpty()) {
            LTUi.toast("Only tracks from " + chatTitle(account, hostDialogId) + " or public channels can be queued");
            return;
        }
        String after = model.queue.isEmpty() ? null : model.queue.get(model.queue.size() - 1).itemId;
        call(() -> core.insert(now(), after, es.toArray(new ListenTogetherCore.Entry[0]), null));
        LTUi.toast(es.size() == 1 ? "Added " + es.get(0).title + " to the queue" : "Added " + es.size() + " tracks to the queue");
    }

    void removeItem(String itemId) {
        if (core == null || itemId == null) {
            return;
        }
        LTModel.Item it = model.item(itemId);
        call(() -> core.remove(now(), new String[]{itemId}));
        if (it != null) {
            LTUi.toast("Removed " + it.title + " from the queue");
        }
    }

    void moveItem(String itemId, String afterItemId) {
        if (core == null || itemId == null) {
            return;
        }
        call(() -> core.move(now(), itemId, afterItemId));
    }

    void jumpTo(String itemId) {
        if (core == null) {
            return;
        }
        player.markLocalCommand();
        call(() -> core.jump(now(), itemId));
    }

    void catchUp() {
        call(() -> core.catchUp(now()));
    }

    void leave() {
        if (core == null) {
            return;
        }
        leaving = true;
        call(() -> core.leave(now()));
    }

    void endForEveryone() {
        if (core == null) {
            return;
        }
        leaving = true;
        call(() -> core.endSession(now()));
    }

    void createAndShareInvite() {
        sendInvite();
    }

    void teardown(String message) {
        if (tornDown) {
            return;
        }
        tornDown = true;
        if (prefs().getString("lt_session_id", "").equals(sessionId)) {
            clearSaved();
        }
        AndroidUtilities.cancelRunOnUIThread(tickRunnable);
        closeSocket();
        if (core != null) {
            core.destroy();
            core = null;
        }
        player.release(playlistIsOurs);
        playlistIsOurs = false;
        if (current == this) {
            current = null;
        }
        if (message != null) {
            LTUi.toast(message);
        }
        LTUi.onSessionChanged();
    }

    // ================================================================== intercepted MediaController commands

    /** The queue item this message is, if any. */
    LTModel.Item itemFor(MessageObject m) {
        if (m == null || m.getId() <= 0) {
            return null;
        }
        String mapped = playlistItemIds.get(m);
        if (mapped != null) {
            LTModel.Item it = model.item(mapped);
            if (it != null) {
                return it;
            }
        }
        String chatId = LT.chatIdOf(m);
        String cur = currentItemId();
        LTModel.Item best = null;
        for (LTModel.Item it : model.queue) {
            if (it.msgId == m.getId() && chatId.equals(it.chatId)) {
                if (it.itemId.equals(cur)) {
                    return it;
                }
                if (best == null) {
                    best = it;
                }
            }
        }
        return best;
    }

    String currentItemId() {
        if (core == null) {
            return null;
        }
        core.playback(now(), pb);
        return pb.itemId;
    }

    boolean currentlyPlaying() {
        if (core == null) {
            return false;
        }
        core.playback(now(), pb);
        return pb.itemId != null && pb.playing;
    }

    boolean isInterrupted() {
        return model.interruptionReason != null && !model.interruptionReason.isEmpty();
    }

    private boolean isOtherAudio(MessageObject m) {
        return m.isMusic() || m.isVoice() || m.isRoundVideo() || m.isVideo();
    }

    boolean onPlayRequest(MessageObject m, boolean system) {
        LTModel.Item it = itemFor(m);
        if (it == null) {
            if (!system && isOtherAudio(m)) {
                beginOtherAudio();
            }
            return false;
        }
        if (player.isLoading(m)) {
            // Upstream re-entry while we prepare this item (e.g. download finished): keep it paused.
            player.reapplyLoad(m);
            return true;
        }
        if (system) {
            // Focus regained / the other video ended: rejoin at the live position.
            if (isInterrupted()) {
                call(() -> core.interruptionEnded(now()));
            }
            return true;
        }
        if (isInterrupted()) {
            call(() -> core.catchUp(now()));
        }
        String cur = currentItemId();
        player.markLocalCommand();
        if (it.itemId.equals(cur)) {
            if (!currentlyPlaying()) {
                call(() -> core.play(now()));
            }
        } else {
            call(() -> core.jump(now(), it.itemId));
        }
        return true;
    }

    boolean onPauseRequest(MessageObject m, boolean system) {
        LTModel.Item it = itemFor(m);
        if (it == null) {
            return false;
        }
        if (system) {
            final int reason = LT.systemReason;
            call(() -> core.interruptionBegan(now(), reason));
            return true;
        }
        player.markLocalCommand();
        if (currentlyPlaying()) {
            call(() -> core.pause(now()));
        }
        return true;
    }

    boolean onSeekRequest(MessageObject m, float progress, long ms) {
        LTModel.Item it = itemFor(m);
        if (it == null) {
            return false;
        }
        long pos = ms;
        if (pos < 0) {
            long dur = it.durationMs > 0 ? it.durationMs : Math.round(m.getDuration() * 1000);
            pos = (long) (Math.max(0f, Math.min(1f, progress)) * dur);
        }
        final long p = pos;
        player.markLocalCommand();
        call(() -> core.seek(now(), p));
        return true;
    }

    private boolean playerOnSession() {
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        return playing == null || itemFor(playing) != null;
    }

    boolean onNextRequest() {
        if (!playerOnSession()) {
            return false;
        }
        player.markLocalCommand();
        call(() -> core.next(now()));
        return true;
    }

    boolean onPreviousRequest() {
        if (!playerOnSession()) {
            return false;
        }
        player.markLocalCommand();
        call(() -> core.previous(now()));
        return true;
    }

    boolean onJumpRequest(MessageObject m) {
        LTModel.Item it = itemFor(m);
        if (it == null) {
            return false;
        }
        if (it.itemId.equals(currentItemId())) {
            return onPlayRequest(m, false);
        }
        jumpTo(it.itemId);
        return true;
    }

    boolean onSetPlaylistRequest(MessageObject current) {
        LTModel.Item it = itemFor(current);
        if (it != null) {
            return onJumpRequest(current);
        }
        if (isOtherAudio(current)) {
            beginOtherAudio();
            playlistIsOurs = false;
        }
        return false;
    }

    boolean onOrderRequest(int type) {
        if (type == 1) {
            LTUi.toast("Reverse order isn't available in Listen Together");
            return true;
        }
        boolean on = type == 2;
        call(() -> core.setShuffle(now(), on));
        return true;
    }

    boolean onRepeatMenu(int id) {
        if (core == null) {
            return false;
        }
        switch (id) {
            case 1:
                LTUi.toast("Reverse order isn't available in Listen Together");
                return true;
            case 2: {
                boolean on = !model.shuffle;
                call(() -> core.setShuffle(now(), on));
                return true;
            }
            case 3: {
                int mode = "one".equals(model.repeat) ? ListenTogetherCore.REPEAT_OFF : ListenTogetherCore.REPEAT_ONE;
                call(() -> core.setRepeat(now(), mode));
                return true;
            }
            case 4: {
                int mode = "all".equals(model.repeat) ? ListenTogetherCore.REPEAT_OFF : ListenTogetherCore.REPEAT_ALL;
                call(() -> core.setRepeat(now(), mode));
                return true;
            }
        }
        return false;
    }

    private void beginOtherAudio() {
        if (core == null) {
            return;
        }
        player.prepareForOtherAudio();
        call(() -> core.interruptionBegan(now(), ListenTogetherCore.INTERRUPT_OTHER_AUDIO));
    }

    /** The other audio (voice message, another song, video) finished: rejoin automatically. */
    void otherAudioEnded() {
        if (core == null) {
            return;
        }
        playlistIsOurs = true;
        call(() -> core.interruptionEnded(now()));
    }
}
