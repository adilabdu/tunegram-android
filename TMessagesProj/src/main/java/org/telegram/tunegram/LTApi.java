package org.telegram.tunegram;

import android.os.SystemClock;
import android.text.TextUtils;

import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/**
 * Tunegram sync server: HTTP API (PROTOCOL.md §3) and the zero-tap sign-in (PLAN §4.4):
 * resolve @TunegramSyncBot → messages.getBotApp("listen") → messages.requestAppWebView
 * (write_allowed=false, no UI) → take tgWebAppData (Telegram-signed initData) from the URL
 * fragment → POST /v1/auth → our session token.
 */
final class LTApi {

    static final String HOST = "tunegram-listen-together.tunegram-listen-together-backend.workers.dev";
    static final String BASE = "https://" + HOST;
    static final String WS_BASE = "wss://" + HOST;
    static final String BOT_USERNAME = "TunegramSyncBot";
    static final String APP_SHORT_NAME = "listen";

    interface Callback<T> {
        /** Exactly one of result / error is non-null. Always on the UI thread. */
        void run(T result, String error);
    }

    static final class Auth {
        final String token;
        final long expiresAtS;
        final String userId;
        final String name;
        final long obtainedAt;

        Auth(String token, long expiresAtS, String userId, String name) {
            this.token = token;
            this.expiresAtS = expiresAtS;
            this.userId = userId;
            this.name = name;
            this.obtainedAt = SystemClock.elapsedRealtime();
        }

        boolean freshEnough() {
            return System.currentTimeMillis() / 1000 < expiresAtS - 120;
        }
    }

    private static Auth cachedAuth;
    private static int cachedAuthAccount = -1;

    private LTApi() {
    }

    // ---------------------------------------------------------------- HTTP

    static void post(String path, String token, JSONObject body, Callback<JSONObject> cb) {
        Utilities.globalQueue.postRunnable(() -> {
            JSONObject result = null;
            String error = null;
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(BASE + path).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(15000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setRequestProperty("User-Agent", "Tunegram-Android/1");
                if (token != null) {
                    c.setRequestProperty("Authorization", "Bearer " + token);
                }
                byte[] out = (body != null ? body.toString() : "{}").getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(out);
                }
                int code = c.getResponseCode();
                InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
                String text = is != null ? readAll(is) : "";
                JSONObject json = text.isEmpty() ? new JSONObject() : new JSONObject(text);
                if (code >= 200 && code < 300) {
                    result = json;
                } else {
                    JSONObject err = json.optJSONObject("error");
                    error = err != null ? err.optString("code", "http_" + code) : "http_" + code;
                }
            } catch (Throwable e) {
                FileLog.e(e);
                error = "network";
            } finally {
                if (c != null) {
                    c.disconnect();
                }
            }
            final JSONObject r = result;
            final String er = error;
            AndroidUtilities.runOnUIThread(() -> cb.run(r, er));
        });
    }

    private static String readAll(InputStream is) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) {
            bos.write(buf, 0, n);
        }
        is.close();
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- Auth

    static Auth cachedAuth(int account) {
        return cachedAuthAccount == account ? cachedAuth : null;
    }

    /** Returns a valid session token for this Telegram account, signing in silently if needed. */
    static void auth(int account, boolean force, Callback<Auth> cb) {
        if (!force && cachedAuthAccount == account && cachedAuth != null && cachedAuth.freshEnough()) {
            cb.run(cachedAuth, null);
            return;
        }
        fetchInitData(account, (initData, error) -> {
            if (initData == null) {
                android.util.Log.i("Tunegram", "initData failed: " + error);
                cb.run(null, error);
                return;
            }
            JSONObject body = new JSONObject();
            try {
                body.put("init_data", initData);
            } catch (Exception ignore) {
            }
            android.util.Log.i("Tunegram", "initData received silently (" + initData.length() + " chars), exchanging at /v1/auth");
            post("/v1/auth", null, body, (res, err) -> {
                if (res == null) {
                    android.util.Log.i("Tunegram", "auth failed: " + err);
                    cb.run(null, err);
                    return;
                }
                JSONObject user = res.optJSONObject("user");
                Auth a = new Auth(res.optString("token"), res.optLong("expires_at"),
                        user != null ? user.optString("id") : "", user != null ? user.optString("name") : "");
                if (TextUtils.isEmpty(a.token)) {
                    cb.run(null, "bad_auth_response");
                    return;
                }
                cachedAuth = a;
                cachedAuthAccount = account;
                android.util.Log.i("Tunegram", "auth ok user=" + a.userId + " expires_at=" + a.expiresAtS);
                cb.run(a, null);
            });
        });
    }

    /** Telegram-signed Mini App initData for our bot, without any UI. */
    static void fetchInitData(int account, Callback<String> cb) {
        MessagesController mc = MessagesController.getInstance(account);
        mc.getUserNameResolver().resolve(BOT_USERNAME, null, peerId -> {
            if (peerId == null || peerId <= 0 || peerId == Long.MAX_VALUE) {
                cb.run(null, "bot_not_found");
                return;
            }
            TLRPC.User bot = mc.getUser(peerId);
            if (bot == null) {
                cb.run(null, "bot_not_found");
                return;
            }
            TLRPC.TL_messages_getBotApp getBotApp = new TLRPC.TL_messages_getBotApp();
            TLRPC.TL_inputBotAppShortName app = new TLRPC.TL_inputBotAppShortName();
            app.bot_id = mc.getInputUser(bot);
            app.short_name = APP_SHORT_NAME;
            getBotApp.app = app;
            ConnectionsManager.getInstance(account).sendRequest(getBotApp, (r1, e1) -> AndroidUtilities.runOnUIThread(() -> {
                if (!(r1 instanceof TLRPC.TL_messages_botApp)) {
                    cb.run(null, "get_bot_app: " + (e1 != null ? e1.text : "?"));
                    return;
                }
                TLRPC.TL_messages_botApp botApp = (TLRPC.TL_messages_botApp) r1;
                TLRPC.TL_messages_requestAppWebView req = new TLRPC.TL_messages_requestAppWebView();
                TLRPC.TL_inputBotAppID id = new TLRPC.TL_inputBotAppID();
                id.id = botApp.app.id;
                id.access_hash = botApp.app.access_hash;
                req.app = id;
                req.peer = MessagesController.getInputPeer(bot);
                req.write_allowed = false;
                req.platform = "android";
                ConnectionsManager.getInstance(account).sendRequest(req, (r2, e2) -> AndroidUtilities.runOnUIThread(() -> {
                    if (!(r2 instanceof TLRPC.TL_webViewResultUrl)) {
                        cb.run(null, "request_app_web_view: " + (e2 != null ? e2.text : "?"));
                        return;
                    }
                    String initData = initDataFromUrl(((TLRPC.TL_webViewResultUrl) r2).url);
                    if (initData == null) {
                        cb.run(null, "no_init_data");
                    } else {
                        cb.run(initData, null);
                    }
                }), ConnectionsManager.RequestFlagFailOnServerErrors);
            }), ConnectionsManager.RequestFlagFailOnServerErrors);
        });
    }

    static String initDataFromUrl(String url) {
        if (url == null) {
            return null;
        }
        int hash = url.indexOf('#');
        if (hash < 0) {
            return null;
        }
        String fragment = url.substring(hash + 1);
        for (String part : fragment.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && "tgWebAppData".equals(part.substring(0, eq))) {
                try {
                    return URLDecoder.decode(part.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }
}
