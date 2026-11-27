package org.telegram.tunegram;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/**
 * Queue entry (chat_id, msg_id) → playable MessageObject, fetched with this account's own
 * access (PLAN §4.1 "Media resolver"). File references refresh by themselves in FileLoader.
 */
final class LTResolver {

    interface Done {
        void run(MessageObject message);
    }

    private final int account;
    private final HashMap<String, MessageObject> cache = new HashMap<>();
    private final HashSet<String> failed = new HashSet<>();
    private final HashMap<String, ArrayList<Done>> waiting = new HashMap<>();

    LTResolver(int account) {
        this.account = account;
    }

    static String key(long dialogId, long msgId) {
        return dialogId + ":" + msgId;
    }

    void remember(MessageObject m) {
        if (m != null && m.getId() > 0) {
            cache.put(key(m.getDialogId(), m.getId()), m);
        }
    }

    MessageObject get(LTModel.Item it) {
        if (it == null) {
            return null;
        }
        long did = LT.dialogIdFromChatId(it.chatId);
        MessageObject m = cache.get(key(did, it.msgId));
        if (m == null) {
            m = findLoaded(did, (int) it.msgId);
            if (m != null && docMatches(m, it)) {
                cache.put(key(did, it.msgId), m);
            } else {
                m = null;
            }
        }
        return m;
    }

    boolean hasFailed(LTModel.Item it) {
        return it != null && failed.contains(key(LT.dialogIdFromChatId(it.chatId), it.msgId));
    }

    private MessageObject findLoaded(long did, int msgId) {
        MediaController mc = MediaController.getInstance();
        MessageObject playing = mc.getPlayingMessageObject();
        if (playing != null && playing.getDialogId() == did && playing.getId() == msgId) {
            return playing;
        }
        for (MessageObject m : mc.getPlaylist()) {
            if (m != null && m.getDialogId() == did && m.getId() == msgId) {
                return m;
            }
        }
        return null;
    }

    /** Resolves one entry (cache → loaded playlist → server). Calls back on the UI thread; null = unavailable. */
    void resolve(LTModel.Item it, Done done) {
        MessageObject m = get(it);
        if (m != null) {
            done.run(m);
            return;
        }
        ArrayList<LTModel.Item> one = new ArrayList<>();
        one.add(it);
        String k = key(LT.dialogIdFromChatId(it.chatId), it.msgId);
        ArrayList<Done> list = waiting.get(k);
        if (list != null) {
            list.add(done);
            return;
        }
        list = new ArrayList<>();
        list.add(done);
        waiting.put(k, list);
        fetch(one);
    }

    /** Fetches every entry not resolved yet (batched per chat); then calls onUpdate once. */
    void prefetch(List<LTModel.Item> items, Runnable onUpdate) {
        HashMap<Long, ArrayList<LTModel.Item>> byChat = new HashMap<>();
        for (LTModel.Item it : items) {
            if (get(it) != null || hasFailed(it)) {
                continue;
            }
            String k = key(LT.dialogIdFromChatId(it.chatId), it.msgId);
            if (waiting.containsKey(k)) {
                continue;
            }
            waiting.put(k, new ArrayList<>());
            long did = LT.dialogIdFromChatId(it.chatId);
            ArrayList<LTModel.Item> l = byChat.get(did);
            if (l == null) {
                byChat.put(did, l = new ArrayList<>());
            }
            l.add(it);
        }
        if (byChat.isEmpty()) {
            return;
        }
        final int[] remaining = {0};
        for (ArrayList<LTModel.Item> l : byChat.values()) {
            for (int i = 0; i < l.size(); i += 100) {
                remaining[0]++;
            }
        }
        for (ArrayList<LTModel.Item> l : byChat.values()) {
            for (int i = 0; i < l.size(); i += 100) {
                fetchBatch(new ArrayList<>(l.subList(i, Math.min(l.size(), i + 100))), () -> {
                    if (--remaining[0] == 0 && onUpdate != null) {
                        onUpdate.run();
                    }
                });
            }
        }
    }

    private void fetch(ArrayList<LTModel.Item> items) {
        fetchBatch(items, null);
    }

    private void fetchBatch(ArrayList<LTModel.Item> items, Runnable after) {
        if (items.isEmpty()) {
            if (after != null) after.run();
            return;
        }
        LTModel.Item first = items.get(0);
        long did = LT.dialogIdFromChatId(first.chatId);
        if (did < 0 && LT.isChannelChatId(first.chatId)) {
            MessagesController mc = MessagesController.getInstance(account);
            TLRPC.Chat chat = mc.getChat(-did);
            if (chat == null && !TextUtils.isEmpty(first.chatUsername)) {
                mc.getUserNameResolver().resolve(first.chatUsername, null, peerId -> {
                    if (peerId == null || mc.getChat(-did) == null) {
                        finish(items, null, after);
                    } else {
                        requestChannel(did, items, after);
                    }
                });
                return;
            }
            if (chat == null) {
                // Not cached in memory: try the local database once, then the server.
                MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> {
                    TLRPC.Chat c = MessagesStorage.getInstance(account).getChat(-did);
                    AndroidUtilities.runOnUIThread(() -> {
                        if (c != null) {
                            mc.putChat(c, true);
                            requestChannel(did, items, after);
                        } else {
                            finish(items, null, after);
                        }
                    });
                });
                return;
            }
            requestChannel(did, items, after);
        } else {
            TLRPC.TL_messages_getMessages req = new TLRPC.TL_messages_getMessages();
            for (LTModel.Item it : items) {
                req.id.add((int) it.msgId);
            }
            ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> finish(items, res, after)));
        }
    }

    private void requestChannel(long did, ArrayList<LTModel.Item> items, Runnable after) {
        TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();
        req.channel = MessagesController.getInstance(account).getInputChannel(-did);
        for (LTModel.Item it : items) {
            req.id.add((int) it.msgId);
        }
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> finish(items, res, after)));
    }

    private static boolean docMatches(MessageObject m, LTModel.Item it) {
        if (m == null || m.getDocument() == null) {
            return false;
        }
        return TextUtils.isEmpty(it.docId) || "0".equals(it.docId) || String.valueOf(m.getDocument().id).equals(it.docId);
    }

    /**
     * Message ids are per account in private chats and basic groups, so (chat, msg_id) from another
     * member can point at a different message here. Fall back to finding the same document among the
     * chat's recent music (up to 300 tracks).
     */
    private void searchByDocument(LTModel.Item it, long did, int offsetId, int page, Done done) {
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = MessagesController.getInstance(account).getInputPeer(did);
        if (req.peer == null || page >= 3) {
            done.run(null);
            return;
        }
        req.q = "";
        req.filter = new TLRPC.TL_inputMessagesFilterMusic();
        req.limit = 100;
        req.offset_id = offsetId;
        ConnectionsManager.getInstance(account).sendRequest(req, (res, err) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(res instanceof TLRPC.messages_Messages)) {
                done.run(null);
                return;
            }
            TLRPC.messages_Messages r = (TLRPC.messages_Messages) res;
            MessagesController.getInstance(account).putUsers(r.users, false);
            MessagesController.getInstance(account).putChats(r.chats, false);
            int minId = Integer.MAX_VALUE;
            for (TLRPC.Message msg : r.messages) {
                minId = Math.min(minId, msg.id);
                TLRPC.Document d = MessageObject.getDocument(msg);
                if (d != null && String.valueOf(d.id).equals(it.docId)) {
                    MessageObject m = new MessageObject(account, msg, false, true);
                    done.run(m.isMusic() ? m : null);
                    return;
                }
            }
            if (r.messages.size() < 100 || minId == Integer.MAX_VALUE) {
                done.run(null);
            } else {
                searchByDocument(it, did, minId, page + 1, done);
            }
        }));
    }

    private void finish(ArrayList<LTModel.Item> items, TLObject res, Runnable after) {
        HashMap<Integer, TLRPC.Message> byId = new HashMap<>();
        if (res instanceof TLRPC.messages_Messages) {
            TLRPC.messages_Messages r = (TLRPC.messages_Messages) res;
            MessagesController.getInstance(account).putUsers(r.users, false);
            MessagesController.getInstance(account).putChats(r.chats, false);
            for (TLRPC.Message msg : r.messages) {
                byId.put(msg.id, msg);
            }
        }
        for (LTModel.Item it : items) {
            long did = LT.dialogIdFromChatId(it.chatId);
            String k = key(did, it.msgId);
            TLRPC.Message msg = byId.get((int) it.msgId);
            MessageObject m = null;
            if (msg != null && !(msg instanceof TLRPC.TL_messageEmpty) && MessageObject.getDialogId(msg) == did) {
                m = new MessageObject(account, msg, false, true);
                if (!m.isMusic() || !docMatches(m, it)) {
                    m = null;
                }
            }
            if (m == null && !LT.isChannelChatId(it.chatId) && !TextUtils.isEmpty(it.docId)) {
                final ArrayList<Done> list = waiting.remove(k);
                searchByDocument(it, did, 0, 0, found -> {
                    if (found != null) {
                        cache.put(k, found);
                    } else {
                        failed.add(k);
                    }
                    if (list != null) {
                        for (Done d : list) {
                            d.run(found);
                        }
                    }
                });
                continue;
            }
            if (m != null) {
                cache.put(k, m);
            } else {
                failed.add(k);
            }
            ArrayList<Done> list = waiting.remove(k);
            if (list != null) {
                for (Done d : list) {
                    d.run(m);
                }
            }
        }
        if (after != null) {
            after.run();
        }
    }
}
