// JNI bridge for the Listen Together session core (org.telegram.tunegram.ListenTogetherCore).
//
// The core is not thread-safe; the Java side calls it from one thread (the UI thread).
// Strings cross the boundary as real UTF-8 <-> UTF-16 (not JNI "modified UTF-8"), so
// track titles with emoji survive both ways.
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "tunegram/lt_core.h"

namespace {

std::string to_utf8(JNIEnv* env, jstring s) {
  std::string out;
  if (!s) return out;
  const jsize len = env->GetStringLength(s);
  const jchar* chars = env->GetStringChars(s, nullptr);
  if (!chars) return out;
  out.reserve(static_cast<size_t>(len));
  for (jsize i = 0; i < len; ++i) {
    uint32_t c = chars[i];
    if (c >= 0xD800 && c <= 0xDBFF && i + 1 < len && chars[i + 1] >= 0xDC00 && chars[i + 1] <= 0xDFFF) {
      c = 0x10000 + ((c - 0xD800) << 10) + (chars[i + 1] - 0xDC00);
      ++i;
    } else if (c >= 0xD800 && c <= 0xDFFF) {
      c = 0xFFFD;
    }
    if (c < 0x80) {
      out.push_back(static_cast<char>(c));
    } else if (c < 0x800) {
      out.push_back(static_cast<char>(0xC0 | (c >> 6)));
      out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
    } else if (c < 0x10000) {
      out.push_back(static_cast<char>(0xE0 | (c >> 12)));
      out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
    } else {
      out.push_back(static_cast<char>(0xF0 | (c >> 18)));
      out.push_back(static_cast<char>(0x80 | ((c >> 12) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | ((c >> 6) & 0x3F)));
      out.push_back(static_cast<char>(0x80 | (c & 0x3F)));
    }
  }
  env->ReleaseStringChars(s, chars);
  return out;
}

jstring to_jstring(JNIEnv* env, const char* s, size_t len) {
  if (!s) return nullptr;
  std::vector<jchar> out;
  out.reserve(len);
  size_t i = 0;
  const auto* p = reinterpret_cast<const unsigned char*>(s);
  while (i < len) {
    uint32_t c = p[i];
    size_t n = 0;
    if (c < 0x80) {
      n = 0;
    } else if ((c & 0xE0) == 0xC0) {
      c &= 0x1F;
      n = 1;
    } else if ((c & 0xF0) == 0xE0) {
      c &= 0x0F;
      n = 2;
    } else if ((c & 0xF8) == 0xF0) {
      c &= 0x07;
      n = 3;
    } else {
      out.push_back(0xFFFD);
      ++i;
      continue;
    }
    if (n > 0 && i + n >= len) {
      out.push_back(0xFFFD);
      break;
    }
    bool ok = true;
    for (size_t k = 1; k <= n; ++k) {
      unsigned char cc = p[i + k];
      if ((cc & 0xC0) != 0x80) {
        ok = false;
        break;
      }
      c = (c << 6) | (cc & 0x3F);
    }
    if (!ok) {
      out.push_back(0xFFFD);
      ++i;
      continue;
    }
    i += n + 1;
    if (c >= 0x10000) {
      c -= 0x10000;
      out.push_back(static_cast<jchar>(0xD800 + (c >> 10)));
      out.push_back(static_cast<jchar>(0xDC00 + (c & 0x3FF)));
    } else {
      out.push_back(static_cast<jchar>(c));
    }
  }
  return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

jstring to_jstring(JNIEnv* env, const char* s) { return s ? to_jstring(env, s, strlen(s)) : nullptr; }

inline lt_core* core_of(jlong ptr) { return reinterpret_cast<lt_core*>(static_cast<intptr_t>(ptr)); }

// Cached field ids of ListenTogetherCore$Event and $Playback.
struct EventFields {
  bool ready = false;
  jfieldID type, data, code, fatal, itemId, posMs, refMs, chatId, msgId, docId, title, performer, durationMs,
      chatUsername;
} g_ev;

struct PlaybackFields {
  bool ready = false;
  jfieldID itemId, posMs, playing, serverTimeMs;
} g_pb;

bool init_event_fields(JNIEnv* env, jobject obj) {
  if (g_ev.ready) return true;
  jclass c = env->GetObjectClass(obj);
  const char* S = "Ljava/lang/String;";
  g_ev.type = env->GetFieldID(c, "type", "I");
  g_ev.data = env->GetFieldID(c, "data", S);
  g_ev.code = env->GetFieldID(c, "code", S);
  g_ev.fatal = env->GetFieldID(c, "fatal", "Z");
  g_ev.itemId = env->GetFieldID(c, "itemId", S);
  g_ev.posMs = env->GetFieldID(c, "posMs", "J");
  g_ev.refMs = env->GetFieldID(c, "refMs", "J");
  g_ev.chatId = env->GetFieldID(c, "chatId", S);
  g_ev.msgId = env->GetFieldID(c, "msgId", "J");
  g_ev.docId = env->GetFieldID(c, "docId", S);
  g_ev.title = env->GetFieldID(c, "title", S);
  g_ev.performer = env->GetFieldID(c, "performer", S);
  g_ev.durationMs = env->GetFieldID(c, "durationMs", "J");
  g_ev.chatUsername = env->GetFieldID(c, "chatUsername", S);
  env->DeleteLocalRef(c);
  if (env->ExceptionCheck()) return false;
  g_ev.ready = true;
  return true;
}

bool init_playback_fields(JNIEnv* env, jobject obj) {
  if (g_pb.ready) return true;
  jclass c = env->GetObjectClass(obj);
  g_pb.itemId = env->GetFieldID(c, "itemId", "Ljava/lang/String;");
  g_pb.posMs = env->GetFieldID(c, "posMs", "J");
  g_pb.playing = env->GetFieldID(c, "playing", "Z");
  g_pb.serverTimeMs = env->GetFieldID(c, "serverTimeMs", "J");
  env->DeleteLocalRef(c);
  if (env->ExceptionCheck()) return false;
  g_pb.ready = true;
  return true;
}

void set_str(JNIEnv* env, jobject obj, jfieldID f, const char* s, size_t len) {
  jstring js = s ? to_jstring(env, s, len) : nullptr;
  env->SetObjectField(obj, f, js);
  if (js) env->DeleteLocalRef(js);
}

void set_str(JNIEnv* env, jobject obj, jfieldID f, const char* s) { set_str(env, obj, f, s, s ? strlen(s) : 0); }

// Keeps UTF-8 copies of a String[] alive for one call.
struct StrArray {
  std::vector<std::string> values;
  std::vector<bool> present;
  StrArray(JNIEnv* env, jobjectArray arr, jsize n) {
    values.resize(static_cast<size_t>(n));
    present.resize(static_cast<size_t>(n), false);
    if (!arr) return;
    jsize len = env->GetArrayLength(arr);
    for (jsize i = 0; i < n && i < len; ++i) {
      auto s = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
      if (s) {
        values[static_cast<size_t>(i)] = to_utf8(env, s);
        present[static_cast<size_t>(i)] = true;
        env->DeleteLocalRef(s);
      }
    }
  }
  const char* get(jsize i) const {
    return present[static_cast<size_t>(i)] ? values[static_cast<size_t>(i)].c_str() : nullptr;
  }
};

}  // namespace

#define LT_JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_org_telegram_tunegram_ListenTogetherCore_##name

LT_JNI(jstring, nativeVersion)(JNIEnv* env, jclass) { return to_jstring(env, lt_core_version()); }

LT_JNI(jlong, nativeCreate)(JNIEnv* env, jclass, jstring deviceId, jstring token, jlong seed) {
  std::string dev = to_utf8(env, deviceId);
  std::string tok = to_utf8(env, token);
  lt_config cfg{};
  cfg.device_id = dev.c_str();
  cfg.token = tok.c_str();
  cfg.protocol_version = 0;
  cfg.seed = static_cast<uint64_t>(seed);
  return static_cast<jlong>(reinterpret_cast<intptr_t>(lt_core_create(&cfg)));
}

LT_JNI(void, nativeDestroy)(JNIEnv*, jclass, jlong ptr) { lt_core_destroy(core_of(ptr)); }

LT_JNI(void, nativeStart)(JNIEnv*, jclass, jlong ptr, jlong now) { lt_core_start(core_of(ptr), now); }
LT_JNI(void, nativeOnOpen)(JNIEnv*, jclass, jlong ptr, jlong now) { lt_core_on_open(core_of(ptr), now); }
LT_JNI(void, nativeOnClose)(JNIEnv*, jclass, jlong ptr, jlong now, jint code) {
  lt_core_on_close(core_of(ptr), now, code);
}
LT_JNI(void, nativeOnMessage)(JNIEnv* env, jclass, jlong ptr, jlong now, jbyteArray data) {
  if (!data) return;
  jsize len = env->GetArrayLength(data);
  std::string buf(static_cast<size_t>(len), '\0');
  env->GetByteArrayRegion(data, 0, len, reinterpret_cast<jbyte*>(buf.data()));
  lt_core_on_message(core_of(ptr), now, buf.data(), buf.size());
}
LT_JNI(void, nativeTick)(JNIEnv*, jclass, jlong ptr, jlong now) { lt_core_tick(core_of(ptr), now); }
LT_JNI(jlong, nativeNextTimeout)(JNIEnv*, jclass, jlong ptr) { return lt_core_next_timeout(core_of(ptr)); }
LT_JNI(void, nativeSetToken)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring token) {
  std::string tok = to_utf8(env, token);
  lt_core_set_token(core_of(ptr), now, tok.c_str());
}

LT_JNI(void, nativePlayerReady)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item) {
  std::string id = to_utf8(env, item);
  lt_core_player_ready(core_of(ptr), now, id.c_str());
}
LT_JNI(void, nativePlayerStarted)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item, jlong pos) {
  std::string id = to_utf8(env, item);
  lt_core_player_started(core_of(ptr), now, id.c_str(), pos);
}
LT_JNI(void, nativePlayerPosition)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item, jlong pos,
                                   jboolean playing) {
  std::string id = to_utf8(env, item);
  lt_core_player_position(core_of(ptr), now, id.c_str(), pos, playing ? 1 : 0);
}
LT_JNI(void, nativePlayerEnded)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item) {
  std::string id = to_utf8(env, item);
  lt_core_player_ended(core_of(ptr), now, id.c_str());
}
LT_JNI(void, nativePlayerBuffering)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item, jboolean on) {
  std::string id = to_utf8(env, item);
  lt_core_player_buffering(core_of(ptr), now, id.c_str(), on ? 1 : 0);
}
LT_JNI(void, nativePlayerFailed)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item) {
  std::string id = to_utf8(env, item);
  lt_core_player_failed(core_of(ptr), now, id.c_str());
}

LT_JNI(jint, nativePlay)(JNIEnv*, jclass, jlong ptr, jlong now) { return lt_core_play(core_of(ptr), now); }
LT_JNI(jint, nativePause)(JNIEnv*, jclass, jlong ptr, jlong now) { return lt_core_pause(core_of(ptr), now); }
LT_JNI(jint, nativeSeek)(JNIEnv*, jclass, jlong ptr, jlong now, jlong pos) {
  return lt_core_seek(core_of(ptr), now, pos);
}
LT_JNI(jint, nativeNext)(JNIEnv*, jclass, jlong ptr, jlong now) { return lt_core_next(core_of(ptr), now); }
LT_JNI(jint, nativePrevious)(JNIEnv*, jclass, jlong ptr, jlong now) { return lt_core_previous(core_of(ptr), now); }
LT_JNI(jint, nativeJump)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item) {
  std::string id = to_utf8(env, item);
  return lt_core_jump(core_of(ptr), now, id.c_str());
}

LT_JNI(jint, nativeInsert)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring after, jobjectArray itemIds,
                           jobjectArray chatIds, jlongArray msgIds, jobjectArray docIds, jobjectArray titles,
                           jobjectArray performers, jlongArray durations, jobjectArray usernames,
                           jobjectArray outIds) {
  if (!chatIds || !msgIds) return LT_ERR_INVALID;
  const jsize n = env->GetArrayLength(chatIds);
  if (n <= 0 || env->GetArrayLength(msgIds) < n) return LT_ERR_INVALID;
  StrArray ids(env, itemIds, n), chats(env, chatIds, n), docs(env, docIds, n), tts(env, titles, n),
      perfs(env, performers, n), users(env, usernames, n);
  std::vector<jlong> mids(static_cast<size_t>(n), 0), durs(static_cast<size_t>(n), 0);
  env->GetLongArrayRegion(msgIds, 0, n, mids.data());
  if (durations && env->GetArrayLength(durations) >= n) env->GetLongArrayRegion(durations, 0, n, durs.data());
  std::vector<lt_entry> entries(static_cast<size_t>(n));
  for (jsize i = 0; i < n; ++i) {
    lt_entry& e = entries[static_cast<size_t>(i)];
    e.item_id = ids.get(i);
    e.chat_id = chats.get(i) ? chats.get(i) : "";
    e.msg_id = mids[static_cast<size_t>(i)];
    e.doc_id = docs.get(i) ? docs.get(i) : "";
    e.title = tts.get(i) ? tts.get(i) : "";
    e.performer = perfs.get(i) ? perfs.get(i) : "";
    e.duration_ms = durs[static_cast<size_t>(i)];
    e.chat_username = users.get(i);
  }
  std::string after_s = to_utf8(env, after);
  const char* out_json = nullptr;
  jint r = lt_core_insert(core_of(ptr), now, after ? after_s.c_str() : nullptr, entries.data(), entries.size(),
                          &out_json);
  if (outIds && env->GetArrayLength(outIds) > 0) {
    jstring js = to_jstring(env, out_json);
    env->SetObjectArrayElement(outIds, 0, js);
    if (js) env->DeleteLocalRef(js);
  }
  return r;
}

LT_JNI(jint, nativeRemove)(JNIEnv* env, jclass, jlong ptr, jlong now, jobjectArray itemIds) {
  if (!itemIds) return LT_ERR_INVALID;
  const jsize n = env->GetArrayLength(itemIds);
  if (n <= 0) return LT_ERR_INVALID;
  StrArray ids(env, itemIds, n);
  std::vector<const char*> ptrs;
  for (jsize i = 0; i < n; ++i) {
    if (ids.get(i)) ptrs.push_back(ids.get(i));
  }
  if (ptrs.empty()) return LT_ERR_INVALID;
  return lt_core_remove(core_of(ptr), now, ptrs.data(), ptrs.size());
}

LT_JNI(jint, nativeMove)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring item, jstring after) {
  std::string id = to_utf8(env, item);
  std::string after_s = to_utf8(env, after);
  return lt_core_move(core_of(ptr), now, id.c_str(), after ? after_s.c_str() : nullptr);
}
LT_JNI(jint, nativeSetRepeat)(JNIEnv*, jclass, jlong ptr, jlong now, jint mode) {
  return lt_core_set_repeat(core_of(ptr), now, mode);
}
LT_JNI(jint, nativeSetShuffle)(JNIEnv*, jclass, jlong ptr, jlong now, jboolean on) {
  return lt_core_set_shuffle(core_of(ptr), now, on ? 1 : 0);
}
LT_JNI(jint, nativeKick)(JNIEnv* env, jclass, jlong ptr, jlong now, jstring user) {
  std::string id = to_utf8(env, user);
  return lt_core_kick(core_of(ptr), now, id.c_str());
}
LT_JNI(jint, nativeEndSession)(JNIEnv*, jclass, jlong ptr, jlong now) {
  return lt_core_end_session(core_of(ptr), now);
}
LT_JNI(jint, nativeLeave)(JNIEnv*, jclass, jlong ptr, jlong now) { return lt_core_leave(core_of(ptr), now); }
LT_JNI(void, nativeInterruptionBegan)(JNIEnv*, jclass, jlong ptr, jlong now, jint reason) {
  lt_core_interruption_began(core_of(ptr), now, reason);
}
LT_JNI(void, nativeInterruptionEnded)(JNIEnv*, jclass, jlong ptr, jlong now) {
  lt_core_interruption_ended(core_of(ptr), now);
}
LT_JNI(void, nativeCatchUp)(JNIEnv*, jclass, jlong ptr, jlong now) { lt_core_catch_up(core_of(ptr), now); }

LT_JNI(jboolean, nativePoll)(JNIEnv* env, jclass, jlong ptr, jobject out) {
  if (!out || !init_event_fields(env, out)) return JNI_FALSE;
  lt_event ev{};
  if (!lt_core_poll(core_of(ptr), &ev)) return JNI_FALSE;
  env->SetIntField(out, g_ev.type, ev.type);
  set_str(env, out, g_ev.data, ev.data, ev.len);
  set_str(env, out, g_ev.code, ev.code);
  env->SetBooleanField(out, g_ev.fatal, ev.fatal ? JNI_TRUE : JNI_FALSE);
  set_str(env, out, g_ev.itemId, ev.item_id);
  env->SetLongField(out, g_ev.posMs, ev.pos_ms);
  env->SetLongField(out, g_ev.refMs, ev.ref_ms);
  set_str(env, out, g_ev.chatId, ev.chat_id);
  env->SetLongField(out, g_ev.msgId, ev.msg_id);
  set_str(env, out, g_ev.docId, ev.doc_id);
  set_str(env, out, g_ev.title, ev.title);
  set_str(env, out, g_ev.performer, ev.performer);
  env->SetLongField(out, g_ev.durationMs, ev.duration_ms);
  set_str(env, out, g_ev.chatUsername, ev.chat_username);
  return JNI_TRUE;
}

LT_JNI(jstring, nativeStateJson)(JNIEnv* env, jclass, jlong ptr, jlong now) {
  return to_jstring(env, lt_core_state_json(core_of(ptr), now));
}

LT_JNI(void, nativePlayback)(JNIEnv* env, jclass, jlong ptr, jlong now, jobject out) {
  if (!out || !init_playback_fields(env, out)) return;
  lt_playback pb = lt_core_playback(core_of(ptr), now);
  set_str(env, out, g_pb.itemId, pb.item_id);
  env->SetLongField(out, g_pb.posMs, pb.pos_ms);
  env->SetBooleanField(out, g_pb.playing, pb.playing ? JNI_TRUE : JNI_FALSE);
  env->SetLongField(out, g_pb.serverTimeMs, pb.server_time_ms);
}

LT_JNI(jlong, nativeServerTime)(JNIEnv*, jclass, jlong ptr, jlong now) {
  return lt_core_server_time(core_of(ptr), now);
}
LT_JNI(jlong, nativeClockOffset)(JNIEnv*, jclass, jlong ptr) { return lt_core_clock_offset(core_of(ptr)); }
LT_JNI(jlong, nativeRev)(JNIEnv*, jclass, jlong ptr) { return lt_core_rev(core_of(ptr)); }
