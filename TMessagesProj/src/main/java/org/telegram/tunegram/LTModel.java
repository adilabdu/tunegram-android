package org.telegram.tunegram;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;

/** Snapshot of lt_core_state_json, parsed for the UI and the player adapter. */
final class LTModel {

    static final class Item {
        String itemId;
        String chatId;
        String chatUsername;
        long msgId;
        String docId;
        String title;
        String performer;
        long durationMs;
        String addedBy;

        static Item from(JSONObject o) {
            Item it = new Item();
            it.itemId = o.optString("item_id");
            it.chatId = o.optString("chat_id");
            it.chatUsername = o.optString("chat_username", "");
            it.msgId = o.optLong("msg_id");
            it.docId = o.optString("doc_id");
            it.title = o.optString("title");
            it.performer = o.optString("performer");
            it.durationMs = o.optLong("duration_ms");
            it.addedBy = o.optString("added_by", "");
            return it;
        }
    }

    static final class Participant {
        String userId;
        String name;
        boolean online;
        String state;
        String reason;
    }

    String conn = "idle";
    String error;
    String userId = "";
    long rev;
    String creator = "";
    String hostChatId = "";
    String title = "";
    boolean ended;
    String repeat = "off";
    boolean shuffle;
    String nowItemId;
    long nowPosMs;
    boolean nowPlaying;
    long nowDurationMs;
    final ArrayList<Item> queue = new ArrayList<>();
    final ArrayList<Participant> participants = new ArrayList<>();
    String interruptionReason;
    boolean awaitingCatchUp;

    static LTModel parse(String json) {
        LTModel m = new LTModel();
        try {
            JSONObject o = new JSONObject(json);
            m.conn = o.optString("conn", "idle");
            m.error = o.isNull("error") ? null : o.optString("error");
            m.userId = o.optString("user_id", "");
            m.rev = o.optLong("rev");
            JSONObject s = o.optJSONObject("session");
            if (s != null) {
                m.creator = s.optString("creator", "");
                m.hostChatId = s.optString("host_chat_id", "");
                m.title = s.optString("title", "");
                m.ended = s.optBoolean("ended");
            }
            m.repeat = o.optString("repeat", "off");
            m.shuffle = o.optBoolean("shuffle");
            JSONObject np = o.optJSONObject("now_playing");
            if (np != null) {
                m.nowItemId = np.isNull("item_id") ? null : np.optString("item_id");
                m.nowPosMs = np.optLong("pos_ms");
                m.nowPlaying = np.optBoolean("playing");
                m.nowDurationMs = np.optLong("duration_ms");
            }
            JSONArray q = o.optJSONArray("queue");
            if (q != null) {
                for (int i = 0; i < q.length(); i++) {
                    m.queue.add(Item.from(q.getJSONObject(i)));
                }
            }
            JSONArray ps = o.optJSONArray("participants");
            if (ps != null) {
                for (int i = 0; i < ps.length(); i++) {
                    JSONObject p = ps.getJSONObject(i);
                    Participant pp = new Participant();
                    pp.userId = p.optString("user_id");
                    pp.name = p.optString("name");
                    pp.online = p.optBoolean("online");
                    pp.state = p.optString("state", "offline");
                    pp.reason = p.optString("reason", null);
                    m.participants.add(pp);
                }
            }
            JSONObject li = o.optJSONObject("interruption");
            if (li != null) {
                m.interruptionReason = li.optString("reason");
                m.awaitingCatchUp = li.optBoolean("awaiting_catch_up");
            }
        } catch (Exception ignore) {
        }
        return m;
    }

    Item item(String id) {
        if (id == null) {
            return null;
        }
        for (Item it : queue) {
            if (id.equals(it.itemId)) {
                return it;
            }
        }
        return null;
    }

    int indexOf(String id) {
        for (int i = 0; i < queue.size(); i++) {
            if (queue.get(i).itemId.equals(id)) {
                return i;
            }
        }
        return -1;
    }

    Participant participant(String userId) {
        for (Participant p : participants) {
            if (p.userId.equals(userId)) {
                return p;
            }
        }
        return null;
    }

    boolean isLive() {
        return "live".equals(conn);
    }
}
