package org.telegram.tunegram;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.UserCell;
import org.telegram.ui.Components.AudioPlayerAlert;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.AvatarsImageView;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;

/**
 * Listen Together UI, built from Telegram's own components and theme keys so it looks native:
 * the two-headphones button in the player's track row (solid blue in a session), the
 * "Listening with …" pill in the player, the people sheet (statuses, invite, leave, end),
 * the shared queue (drag to reorder, swipe left to remove, "added by" avatars), the
 * mini-player avatar stack and bulletins such as "Sam added …".
 */
public final class LTUi {

    private LTUi() {
    }

    // ================================================================== bulletins

    static void toast(String text) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                PlayerViews pv = player();
                if (pv != null && pv.container.isAttachedToWindow()) {
                    BulletinFactory.of(pv.container, pv.alert.getResourcesProvider()).createSimpleBulletin(R.raw.ic_save_to_music, text).show();
                } else {
                    BulletinFactory.global().createSimpleBulletin(R.raw.ic_save_to_music, text).show();
                }
            } catch (Exception ignore) {
            }
        });
    }

    static String shortName(LTSession s, String userId) {
        if (userId == null) {
            return "";
        }
        if (userId.equals(s.myUserId())) {
            return "You";
        }
        try {
            TLRPC.User u = MessagesController.getInstance(s.account).getUser(Long.parseLong(userId));
            if (u != null && !TextUtils.isEmpty(u.first_name)) {
                return u.first_name;
            }
        } catch (Exception ignore) {
        }
        LTModel.Participant p = s.model.participant(userId);
        return p != null && !TextUtils.isEmpty(p.name) ? p.name : "Someone";
    }

    static void nowPlaying(LTSession s, LTModel.Item it) {
        toast("Now playing " + it.title);
    }

    static ArrayList<LTModel.Participant> others(LTSession s) {
        ArrayList<LTModel.Participant> r = new ArrayList<>();
        HashSetLite seen = new HashSetLite();
        for (LTModel.Participant p : s.model.participants) {
            if (!p.userId.equals(s.myUserId()) && seen.add(p.userId)) {
                r.add(p);
            }
        }
        return r;
    }

    private static final class HashSetLite extends java.util.HashSet<String> {
    }

    static String names(LTSession s, ArrayList<LTModel.Participant> ps) {
        ArrayList<String> n = new ArrayList<>();
        for (LTModel.Participant p : ps) {
            n.add(shortName(s, p.userId));
        }
        if (n.isEmpty()) return "";
        if (n.size() == 1) return n.get(0);
        if (n.size() > 3) return n.get(0) + ", " + n.get(1) + " and " + (n.size() - 2) + " others";
        return TextUtils.join(", ", n.subList(0, n.size() - 1)) + " and " + n.get(n.size() - 1);
    }

    /** The pill / mini-player line: connection state first, then who is listening. */
    static String statusLine(LTSession s) {
        LTModel m = s.model;
        if ("connecting".equals(m.conn) || "handshaking".equals(m.conn) || "idle".equals(m.conn)) {
            return "Connecting…";
        }
        if ("reconnecting".equals(m.conn) || "auth_required".equals(m.conn)) {
            return "Reconnecting…";
        }
        if (s.isInterrupted()) {
            if ("call".equals(m.interruptionReason)) {
                return m.awaitingCatchUp ? "Paused here after your call · tap to catch up" : "Paused during your call";
            }
            return "Paused here while other audio plays";
        }
        ArrayList<LTModel.Participant> o = others(s);
        if (o.isEmpty()) {
            return "Only you are listening";
        }
        return "Listening with " + names(s, o);
    }

    // ================================================================== the full player (AudioPlayerAlert)

    private static final class PlayerViews {
        AudioPlayerAlert alert;
        FrameLayout container;
        FrameLayout playerLayout;
        AudioPlayerAlert.ClippingTextViewSwitcher title;
        AudioPlayerAlert.ClippingTextViewSwitcher author;
        ActionBar actionBar;
        CharSequence originalTitle;
        FrameLayout button;
        ImageView buttonIcon;
        FrameLayout pill;
        AvatarsImageView pillAvatars;
        TextView pillText;
        boolean coverShown;
    }

    private static WeakReference<PlayerViews> playerRef;

    private static PlayerViews player() {
        PlayerViews pv = playerRef != null ? playerRef.get() : null;
        if (pv != null && !pv.alert.isShowing()) {
            return null;
        }
        return pv;
    }

    /** Called at the end of the AudioPlayerAlert constructor. */
    public static void attachPlayer(AudioPlayerAlert alert, FrameLayout container, FrameLayout playerLayout,
                                    AudioPlayerAlert.ClippingTextViewSwitcher title, AudioPlayerAlert.ClippingTextViewSwitcher author,
                                    ActionBar actionBar) {
        if (!ListenTogetherCore.isAvailable()) {
            return;
        }
        Context ctx = alert.getContext();
        Theme.ResourcesProvider rp = alert.getResourcesProvider();
        PlayerViews pv = new PlayerViews();
        pv.alert = alert;
        pv.container = container;
        pv.playerLayout = playerLayout;
        pv.title = title;
        pv.author = author;
        pv.actionBar = actionBar;

        pv.button = new FrameLayout(ctx);
        pv.buttonIcon = new ImageView(ctx);
        pv.buttonIcon.setScaleType(ImageView.ScaleType.CENTER);
        pv.buttonIcon.setImageDrawable(new TwoHeadphonesDrawable(ctx));
        pv.button.addView(pv.buttonIcon, LayoutHelper.createFrame(36, 36, Gravity.CENTER));
        pv.button.setContentDescription("Listen Together");
        pv.button.setOnClickListener(v -> {
            LTSession s = LTSession.current;
            if (s != null && s.isActive()) {
                openPeople(ctx);
            } else {
                confirmStart(ctx, rp);
            }
        });
        playerLayout.addView(pv.button, LayoutHelper.createFrame(36, 36, Gravity.TOP | Gravity.RIGHT, 0, 24, 20, 0));

        pv.pill = new FrameLayout(ctx);
        pv.pill.setBackground(new android.graphics.drawable.LayerDrawable(new Drawable[]{
                Theme.createRoundRectDrawable(dp(10), Theme.getColor(Theme.key_player_background, rp)),
                Theme.createSimpleSelectorRoundRectDrawable(dp(10),
                        Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.12f),
                        Theme.multAlpha(Theme.getColor(Theme.key_featuredStickers_addButton, rp), 0.22f))}));
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        pv.pillAvatars = new AvatarsImageView(ctx, false);
        pv.pillAvatars.setSize(dp(24));
        pv.pillAvatars.setStepFactor(0.6f);
        pv.pillAvatars.setAvatarsTextSize(dp(10));
        row.addView(pv.pillAvatars, LayoutHelper.createLinear(72, 28, Gravity.CENTER_VERTICAL, 4, 0, 0, 0));
        pv.pillText = new TextView(ctx);
        pv.pillText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        pv.pillText.setTypeface(AndroidUtilities.bold());
        pv.pillText.setTextColor(Theme.getColor(Theme.key_featuredStickers_addButton, rp));
        pv.pillText.setSingleLine(true);
        pv.pillText.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(pv.pillText, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 4, 0));
        ImageView chevron = new ImageView(ctx);
        chevron.setImageResource(R.drawable.msg_arrowright);
        chevron.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_featuredStickers_addButton, rp), PorterDuff.Mode.SRC_IN));
        chevron.setScaleType(ImageView.ScaleType.CENTER);
        row.addView(chevron, LayoutHelper.createLinear(24, 24, Gravity.CENTER_VERTICAL, 0, 0, 8, 0));
        pv.pill.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        pv.pill.setOnClickListener(v -> {
            LTSession s = LTSession.current;
            if (s != null && s.isActive() && s.model.awaitingCatchUp) {
                s.catchUp();
            } else {
                openPeople(ctx);
            }
        });
        pv.pill.setVisibility(View.GONE);
        playerLayout.addView(pv.pill, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 42, Gravity.FILL_HORIZONTAL | Gravity.BOTTOM, 12, 12, 12, 12));

        pv.originalTitle = actionBar.getTitle();
        playerRef = new WeakReference<>(pv);
        int coverPadding = title.getCustomPaddingRight();
        pv.coverShown = !(coverPadding > 0);
        int padding = adjustTitlePadding(alert, coverPadding);
        title.setCustomPaddingRight(padding);
        author.setCustomPaddingRight(padding);
        refreshPlayer(pv);
    }

    /** AudioPlayerAlert.setCustomPaddingRight: make room for our button next to the cover. */
    public static int adjustTitlePadding(AudioPlayerAlert alert, int padding) {
        PlayerViews pv = playerRef != null ? playerRef.get() : null;
        if (pv == null || pv.alert != alert) {
            return padding;
        }
        boolean cover = padding > 0;
        if (cover != pv.coverShown) {
            pv.coverShown = cover;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) pv.button.getLayoutParams();
            lp.rightMargin = dp(cover ? 20 + 44 + 6 : 20);
            pv.button.setLayoutParams(lp);
        }
        return padding + dp(44);
    }

    /** AudioPlayerAlert.updateTitle and session changes. */
    public static void refreshPlayerViews(AudioPlayerAlert alert) {
        PlayerViews pv = playerRef != null ? playerRef.get() : null;
        if (pv != null && pv.alert == alert) {
            refreshPlayer(pv);
        }
    }

    private static void refreshPlayer(PlayerViews pv) {
        LTSession s = LTSession.current;
        boolean in = s != null && s.isActive();
        Theme.ResourcesProvider rp = pv.alert.getResourcesProvider();
        int blue = Theme.getColor(Theme.key_featuredStickers_addButton, rp);
        if (in) {
            pv.button.setBackground(Theme.createCircleDrawable(dp(36), blue));
            pv.buttonIcon.setColorFilter(new PorterDuffColorFilter(0xffffffff, PorterDuff.Mode.SRC_IN));
            pv.button.setContentDescription("Listen Together: people and leave");
        } else {
            pv.button.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector, rp), 1, dp(18)));
            pv.buttonIcon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_player_button, rp), PorterDuff.Mode.SRC_IN));
            pv.button.setContentDescription("Listen Together");
        }
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        boolean canStart = playing != null && playing.isMusic() && playing.getId() > 0;
        pv.button.setVisibility(in || canStart ? View.VISIBLE : View.GONE);

        pv.alert.updateRepeatButton();
        boolean showPill = in && s.ownsPlaylist();
        pv.pill.setVisibility(showPill ? View.VISIBLE : View.GONE);
        if (showPill) {
            pv.pillText.setText(statusLine(s));
            fillAvatars(s, pv.pillAvatars, 3);
            pv.actionBar.setTitle("Shared queue");
            pv.actionBar.setSubtitle("Drag to reorder · swipe left to remove");
        } else if (pv.originalTitle != null) {
            pv.actionBar.setTitle(pv.originalTitle);
            pv.actionBar.setSubtitle(null);
        }
    }

    static void fillAvatars(LTSession s, AvatarsImageView view, int max) {
        int i = 0;
        ArrayList<String> ids = new ArrayList<>();
        ids.add(s.myUserId());
        for (LTModel.Participant p : others(s)) {
            ids.add(p.userId);
        }
        for (String id : ids) {
            if (i >= max) break;
            TLRPC.User u = null;
            try {
                u = MessagesController.getInstance(s.account).getUser(Long.parseLong(id));
            } catch (Exception ignore) {
            }
            if (u != null) {
                view.setObject(i++, s.account, u);
            }
        }
        for (int k = i; k < 3; k++) {
            view.setObject(k, s.account, null);
        }
        view.commitTransition(false);
    }

    // ================================================================== session changes → every attached view

    static void onSessionChanged() {
        PlayerViews pv = player();
        if (pv != null) {
            refreshPlayer(pv);
        }
        MiniViews mv = miniRef != null ? miniRef.get() : null;
        if (mv != null) {
            refreshMini(mv);
        }
        PeopleSheet ps = peopleRef != null ? peopleRef.get() : null;
        if (ps != null) {
            ps.refresh();
        }
    }

    static void onJoined(Activity activity, LTSession s) {
        AndroidUtilities.runOnUIThread(() -> openPlayer(activity), 1500);
    }

    static void openPlayer(Context ctx) {
        BaseFragment f = LaunchActivity.getLastFragment();
        if (f == null || f.getParentActivity() == null) {
            return;
        }
        if (MediaController.getInstance().getPlayingMessageObject() == null) {
            return;
        }
        PlayerViews pv = player();
        if (pv != null) {
            return;
        }
        f.showDialog(new AudioPlayerAlert(f.getParentActivity(), f.getResourceProvider()));
    }

    // ================================================================== start / leave dialogs

    static void confirmStart(Context ctx, Theme.ResourcesProvider rp) {
        MessageObject playing = MediaController.getInstance().getPlayingMessageObject();
        if (playing == null || !playing.isMusic() || playing.getId() <= 0) {
            toast("Play a song from a chat to start Listen Together");
            return;
        }
        String chat = LTSession.chatTitle(playing.currentAccount, playing.getDialogId());
        if (playing.getDialogId() == UserConfig.getInstance(playing.currentAccount).getClientUserId()) {
            chat = "Saved Messages";
        }
        AlertDialog.Builder b = new AlertDialog.Builder(ctx, rp);
        b.setTitle("Listen Together");
        b.setMessage(AndroidUtilities.replaceTags("Play music from **" + chat + "** together. An invite is posted in **" + chat
                + "**: members who tap it hear the same track in sync, and everyone who joins can control the music and edit the queue."));
        b.setPositiveButton("Start", (d, w) -> {
            Activity a = AndroidUtilities.findActivity(ctx);
            LTSession.startFromPlayer(a, MediaController.getInstance().getPlayingMessageObject());
        });
        b.setNegativeButton("Cancel", null);
        b.show();
    }

    static void confirmLeave(LTSession s) {
        BaseFragment f = LaunchActivity.getLastFragment();
        Context ctx = f != null ? f.getParentActivity() : null;
        if (ctx == null) {
            s.leave();
            return;
        }
        ArrayList<LTModel.Participant> o = others(s);
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("Leave Listen Together?");
        b.setMessage(o.isEmpty() ? "Nobody else is listening, so the session ends." : names(s, o) + " will keep listening.");
        b.setPositiveButton("Leave", (d, w) -> s.leave());
        b.setNegativeButton("Cancel", null);
        AlertDialog dialog = b.create();
        dialog.show();
        TextView button = (TextView) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            button.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    static void confirmEnd(Context ctx, LTSession s) {
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("End for everyone?");
        b.setMessage("Listen Together stops for everyone, and everyone goes back to their own music.");
        b.setPositiveButton("End", (d, w) -> s.endForEveryone());
        b.setNegativeButton("Cancel", null);
        AlertDialog dialog = b.create();
        dialog.show();
        TextView button = (TextView) dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE);
        if (button != null) {
            button.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    // ================================================================== people sheet

    private static WeakReference<PeopleSheet> peopleRef;

    static void openPeople(Context ctx) {
        LTSession s = LTSession.current;
        if (s == null || !s.isActive()) {
            return;
        }
        Activity a = AndroidUtilities.findActivity(ctx);
        if (a == null && LaunchActivity.instance != null) {
            a = LaunchActivity.instance;
        }
        if (a == null) {
            return;
        }
        PeopleSheet sheet = new PeopleSheet(a, s);
        peopleRef = new WeakReference<>(sheet);
        sheet.show();
    }

    private static final class PeopleSheet extends BottomSheet {
        private final LTSession s;
        private final LinearLayout list;
        private final AvatarsImageView headerAvatars;
        private final TextView headerTitle;
        private final TextView headerSub;

        PeopleSheet(Context ctx, LTSession s) {
            super(ctx, false);
            this.s = s;
            fixNavigationBar();
            LinearLayout root = new LinearLayout(ctx);
            root.setOrientation(LinearLayout.VERTICAL);

            LinearLayout header = new LinearLayout(ctx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            headerAvatars = new AvatarsImageView(ctx, false);
            headerAvatars.setSize(dp(38));
            headerAvatars.setStepFactor(0.6f);
            headerAvatars.setAvatarsTextSize(dp(15));
            header.addView(headerAvatars, LayoutHelper.createLinear(100, 44, Gravity.CENTER_VERTICAL, 12, 0, 0, 0));
            LinearLayout texts = new LinearLayout(ctx);
            texts.setOrientation(LinearLayout.VERTICAL);
            headerTitle = new TextView(ctx);
            headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 19);
            headerTitle.setTypeface(AndroidUtilities.bold());
            headerTitle.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
            headerTitle.setSingleLine(true);
            headerTitle.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(headerTitle);
            headerSub = new TextView(ctx);
            headerSub.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            headerSub.setTextColor(Theme.getColor(Theme.key_dialogTextGray3));
            texts.addView(headerSub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 1, 0, 0));
            header.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, Gravity.CENTER_VERTICAL, 0, 0, 16, 0));
            root.addView(header, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 10));

            list = new LinearLayout(ctx);
            list.setOrientation(LinearLayout.VERTICAL);
            root.addView(list, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            setCustomView(root);
            setApplyTopPadding(false);
            refresh();
        }

        @Override
        public void dismiss() {
            super.dismiss();
            if (peopleRef != null && peopleRef.get() == this) {
                peopleRef = null;
            }
        }

        void refresh() {
            if (!s.isActive()) {
                dismiss();
                return;
            }
            Context ctx = getContext();
            headerTitle.setText(statusLine(s));
            String chat = LTSession.chatTitle(s.account, s.hostDialogId);
            headerSub.setText("Playing from " + chat + " · everyone can control the music");
            fillAvatars(s, headerAvatars, 3);
            list.removeAllViews();
            ArrayList<LTModel.Participant> ps = new ArrayList<>(s.model.participants);
            Collections.sort(ps, (a, b) -> {
                boolean am = a.userId.equals(s.myUserId()), bm = b.userId.equals(s.myUserId());
                return am == bm ? 0 : (am ? -1 : 1);
            });
            java.util.HashSet<String> seen = new java.util.HashSet<>();
            for (LTModel.Participant p : ps) {
                if (!seen.add(p.userId)) continue;
                UserCell cell = new UserCell(ctx, 6, 0, false);
                TLRPC.User u = null;
                try {
                    u = MessagesController.getInstance(s.account).getUser(Long.parseLong(p.userId));
                } catch (Exception ignore) {
                }
                boolean me = p.userId.equals(s.myUserId());
                String name = (u != null ? AndroidUtilitiesName.of(u) : p.name) + (me ? " (you)" : "");
                String status;
                if (!p.online) {
                    status = "offline";
                } else if ("interrupted".equals(p.state)) {
                    status = "call".equals(p.reason) ? "on a call" : "listening to something else";
                } else {
                    status = "connected";
                }
                if (p.userId.equals(s.model.creator)) {
                    status = "creator · " + status;
                }
                cell.setData(u, name, status, 0, false);
                list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 58));
            }
            addAction(ctx, R.drawable.msg_link2, "Post a new invite in " + chat, false, () -> {
                s.createAndShareInvite();
                dismiss();
            });
            if (s.isInterrupted() && s.model.awaitingCatchUp) {
                addAction(ctx, R.drawable.msg_go_up, "Catch up", false, () -> {
                    s.catchUp();
                    dismiss();
                });
            }
            addAction(ctx, R.drawable.msg_leave, "Leave session", true, () -> {
                dismiss();
                confirmLeave(s);
            });
            if (s.isCreator()) {
                addAction(ctx, R.drawable.msg_endcall, "End for everyone", true, () -> {
                    dismiss();
                    confirmEnd(ctx, s);
                });
            }
        }

        private void addAction(Context ctx, int icon, String text, boolean red, Runnable r) {
            BottomSheet.BottomSheetCell cell = new BottomSheet.BottomSheetCell(ctx, 0);
            cell.setTextAndIcon(text, icon);
            if (red) {
                cell.setTextColor(Theme.getColor(Theme.key_text_RedBold));
                cell.setIconColor(Theme.getColor(Theme.key_text_RedBold));
            }
            cell.setBackground(Theme.getSelectorDrawable(false));
            cell.setOnClickListener(v -> r.run());
            list.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        }
    }

    private static final class AndroidUtilitiesName {
        static String of(TLRPC.User u) {
            String n = u.first_name != null ? u.first_name : "";
            if (!TextUtils.isEmpty(u.last_name)) {
                n = n + " " + u.last_name;
            }
            return n;
        }
    }

    // ================================================================== shared queue in the player list

    static boolean dragging;

    /** AudioPlayerAlert: drag (via the row handle) to reorder and swipe left to remove, only for the session queue. */
    public static ItemTouchHelper createQueueTouchHelper(RecyclerListView listView, ArrayList<MessageObject> playlist, RecyclerView.Adapter<?> adapter) {
        return new ItemTouchHelper(new ItemTouchHelper.Callback() {
            private int dragFrom = -1;
            private int dragTo = -1;

            @Override
            public int getMovementFlags(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
                if (!LT.isSessionPlaylist() || viewHolder.getItemViewType() != 0) {
                    return 0;
                }
                return makeMovementFlags(ItemTouchHelper.UP | ItemTouchHelper.DOWN, ItemTouchHelper.LEFT);
            }

            @Override
            public boolean isLongPressDragEnabled() {
                return false;
            }

            @Override
            public boolean onMove(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder, @NonNull RecyclerView.ViewHolder target) {
                int from = viewHolder.getAdapterPosition();
                int to = target.getAdapterPosition();
                if (from < 0 || to < 0 || from >= playlist.size() || to >= playlist.size()) {
                    return false;
                }
                if (dragFrom < 0) {
                    dragFrom = from;
                }
                dragTo = to;
                dragging = true;
                Collections.swap(playlist, from, to);
                adapter.notifyItemMoved(from, to);
                return true;
            }

            @Override
            public void onSwiped(@NonNull RecyclerView.ViewHolder viewHolder, int direction) {
                int pos = viewHolder.getAdapterPosition();
                LTSession s = LT.session();
                if (s == null || pos < 0 || pos >= playlist.size()) {
                    adapter.notifyDataSetChanged();
                    return;
                }
                MessageObject m = playlist.get(pos);
                LTModel.Item it = s.itemFor(m);
                if (it == null) {
                    adapter.notifyDataSetChanged();
                    return;
                }
                playlist.remove(pos);
                adapter.notifyItemRemoved(pos);
                s.removeItem(it.itemId);
            }

            @Override
            public void clearView(@NonNull RecyclerView recyclerView, @NonNull RecyclerView.ViewHolder viewHolder) {
                super.clearView(recyclerView, viewHolder);
                viewHolder.itemView.setPressed(false);
                if (dragFrom >= 0 && dragTo >= 0 && dragFrom != dragTo) {
                    LTSession s = LT.session();
                    int to = dragTo;
                    if (s != null && to < playlist.size()) {
                        LTModel.Item it = s.itemFor(playlist.get(to));
                        LTModel.Item after = to > 0 ? s.itemFor(playlist.get(to - 1)) : null;
                        if (it != null) {
                            s.moveItem(it.itemId, after != null ? after.itemId : null);
                            toast("Moved " + it.title + " to number " + (to + 1));
                        }
                    }
                }
                dragFrom = dragTo = -1;
                dragging = false;
                LTSession s = LT.session();
                if (s != null) {
                    AndroidUtilities.runOnUIThread(s::syncPlaylist);
                }
            }

            @Override
            public void onSelectedChanged(RecyclerView.ViewHolder viewHolder, int actionState) {
                if (viewHolder != null) {
                    listView.hideSelector(false);
                }
                if (actionState != ItemTouchHelper.ACTION_STATE_IDLE) {
                    listView.cancelClickRunnables(false);
                    if (viewHolder != null) {
                        viewHolder.itemView.setPressed(true);
                    }
                }
                super.onSelectedChanged(viewHolder, actionState);
            }
        });
    }

    private static AvatarDrawable addedByDrawable;
    private static final android.graphics.RectF tmpRect = new android.graphics.RectF();

    /** AudioPlayerCell.onDraw: small "added by" avatar for session queue rows. */
    public static void drawAddedBy(View cell, Canvas canvas, MessageObject m) {
        LTSession s = LT.session();
        if (s == null || m == null || !s.ownsPlaylist()) {
            return;
        }
        LTModel.Item it = s.itemFor(m);
        if (it == null || TextUtils.isEmpty(it.addedBy)) {
            return;
        }
        TLRPC.User u = null;
        try {
            u = MessagesController.getInstance(s.account).getUser(Long.parseLong(it.addedBy));
        } catch (Exception ignore) {
        }
        if (addedByDrawable == null) {
            addedByDrawable = new AvatarDrawable();
            addedByDrawable.setTextSize(dp(9));
        }
        if (u != null) {
            addedByDrawable.setInfo(s.account, u);
        } else {
            LTModel.Participant p = s.model.participant(it.addedBy);
            addedByDrawable.setInfo(0L, p != null ? p.name : "?", null);
        }
        int size = dp(22);
        int cx = cell.getMeasuredWidth() - dp(48 + 6) - size / 2;
        int cy = cell.getMeasuredHeight() / 2;
        addedByDrawable.setBounds(cx - size / 2, cy - size / 2, cx + size / 2, cy + size / 2);
        canvas.save();
        android.graphics.Path clip = new android.graphics.Path();
        clip.addCircle(cx, cy, size / 2f, android.graphics.Path.Direction.CW);
        canvas.clipPath(clip);
        addedByDrawable.draw(canvas);
        canvas.restore();
    }

    // ================================================================== mini-player (FragmentContextView)

    private static final class MiniViews {
        FrameLayout root;
        AvatarsImageView avatars;
        View title;
    }

    private static WeakReference<MiniViews> miniRef;
    private static final java.util.WeakHashMap<FrameLayout, MiniViews> miniViews = new java.util.WeakHashMap<>();

    /** FragmentContextView.checkPlayer for a music track: avatar stack while in a session. */
    public static void decorateMiniPlayer(FrameLayout fcv, View titleView) {
        MiniViews mv = miniViews.get(fcv);
        if (mv == null) {
            if (!ListenTogetherCore.isAvailable()) {
                return;
            }
            mv = new MiniViews();
            mv.root = fcv;
            mv.title = titleView;
            mv.avatars = new AvatarsImageView(fcv.getContext(), false);
            mv.avatars.setSize(dp(20));
            mv.avatars.setStepFactor(0.55f);
            mv.avatars.setAvatarsTextSize(dp(9));
            mv.avatars.setVisibility(View.GONE);
            fcv.addView(mv.avatars, LayoutHelper.createFrame(56, 36, Gravity.RIGHT | Gravity.TOP, 0, 0, 38, 0));
            miniViews.put(fcv, mv);
        }
        miniRef = new WeakReference<>(mv);
        refreshMini(mv);
    }

    private static void refreshMini(MiniViews mv) {
        LTSession s = LT.session();
        boolean show = s != null && s.ownsPlaylist();
        mv.avatars.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            fillAvatars(s, mv.avatars, 3);
        }
        if (mv.title instanceof AudioPlayerAlert.ClippingTextViewSwitcher) {
            ((AudioPlayerAlert.ClippingTextViewSwitcher) mv.title).setCustomPaddingRight(show ? dp(52) : 0);
        }
    }

    // ================================================================== the button icon

    /** Two overlapping headphones (Telegram's own headphones glyph, drawn twice). */
    static final class TwoHeadphonesDrawable extends Drawable {
        private final Drawable back;
        private final Drawable front;
        private int alpha = 255;

        TwoHeadphonesDrawable(Context ctx) {
            back = ctx.getResources().getDrawable(R.drawable.msg_voice_headphones).mutate();
            front = ctx.getResources().getDrawable(R.drawable.msg_voice_headphones).mutate();
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            android.graphics.Rect b = getBounds();
            int s = dp(18);
            int cx = b.centerX(), cy = b.centerY();
            back.setAlpha((int) (alpha * 0.55f));
            back.setBounds(cx - s / 2 - dp(4), cy - s / 2 - dp(3), cx + s / 2 - dp(4), cy + s / 2 - dp(3));
            back.draw(canvas);
            front.setAlpha(alpha);
            front.setBounds(cx - s / 2 + dp(3), cy - s / 2 + dp(2), cx + s / 2 + dp(3), cy + s / 2 + dp(2));
            front.draw(canvas);
        }

        @Override
        public void setAlpha(int a) {
            alpha = a;
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter colorFilter) {
            back.setColorFilter(colorFilter);
            front.setColorFilter(colorFilter);
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSPARENT;
        }

        @Override
        public int getIntrinsicWidth() {
            return dp(28);
        }

        @Override
        public int getIntrinsicHeight() {
            return dp(28);
        }
    }
}
