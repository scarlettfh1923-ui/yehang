package com.yehang.reader;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 桌面小部件原生数据层：全书镜像 + 事件队列。
 *
 * 书库真身在 WebView localStorage（yehang_v1），原生读不到、也不写它。
 * App 经桥把全书镜像写到 filesDir/widget/mirror.json（JS 防抖、原子写）；
 * 小部件动作只往 events.json 追加绝对值补丁（seq 单调、天然幂等）。
 * {@link #load} = 镜像 + 未确认补丁依 seq 重放；App 启动/回前台对账后 ack，
 * 新镜像带 ackSeq 水位，旧于水位的镜像与补丁一律不再生效（见各方法）。
 *
 * 全部文件读写共用一把静态锁（WidgetEngine 的 widget_state.json 同锁），
 * JS 线程、镜像 IO 线程、小部件广播三方不会写坏同一文件。
 * 损坏不崩：镜像损坏 load 返回 null（小部件空状态，App 下次启动会重发镜像）；
 * 事件队列损坏先把原文件改名保留副本再视为空（水位从镜像 ackSeq 重新起算，
 * seq 不复用已确认号段；副本里未确认的小部件动作就此丢失，不假装恢复）。
 */
public final class WidgetStore {
    private WidgetStore() {}

    public static final class Entry { public String id,section,head,kind,cont,text; public int part,parts;
        public java.util.Map<Integer,String> pinyin=new java.util.HashMap<>(), gaiji=new java.util.HashMap<>(), headGaiji=new java.util.HashMap<>();
        public boolean read,liked; }
    public static final class Book { public String id,title,author; public boolean demo; public int color;
        public org.json.JSONObject gaiji; public java.util.List<Entry> entries=new java.util.ArrayList<>(); }
    public static final class Snapshot { public boolean dark,ruby,autoRead; public String mode,bookId,currentId;
        public java.util.List<String> history=new java.util.ArrayList<>(); public java.util.List<Book> books=new java.util.ArrayList<>(); public long ackSeq; }
    public static final class Ref { public Book book; public Entry entry; public int index; public Ref(Book b,Entry e,int i){book=b;entry=e;index=i;} }
    // Ref.index 恒为书内下标（不是池内下标）：书脊进度线按它画，池内位置要另算。
    // Entry 的 pinyin/gaiji/headGaiji 下标单位是码点（JS Array.from），
    // 绘制切字须按码点（codePoints / offsetByCodePoints），不要按 UTF-16 char，
    // 否则生僻字（代理对）之后注音外字全错位。

    static final Object LOCK = new Object();
    private static final Pattern ACK_SEQ = Pattern.compile("\"ackSeq\"\\s*:\\s*(\\d+)");

    // ---------------------------------------------------------------- 镜像

    /** null = 无镜像/损坏/版本不认；已重放未确认补丁（seq 大于镜像 ackSeq 者）。 */
    public static Snapshot load(Context c) {
        synchronized (LOCK) {
            try {
                String raw = readUtf8(file(c, "mirror.json"));
                if (raw == null || raw.isEmpty()) return null;
                JSONObject m = new JSONObject(raw);
                if (m.optInt("v", -1) != 1 || !(m.opt("books") instanceof JSONArray)) return null;
                Snapshot s = new Snapshot();
                s.dark = m.optBoolean("dark", false);
                s.ruby = m.optBoolean("ruby", true);
                s.autoRead = m.optBoolean("autoRead", true);
                s.mode = modeOf(str(m, "mode", "sequence"));
                s.bookId = str(m, "book", null);
                s.currentId = str(m, "current", null);
                s.history = strings(m.optJSONArray("history"));
                s.ackSeq = Math.max(0, m.optLong("ackSeq", 0));
                JSONArray books = m.getJSONArray("books");
                for (int i = 0; i < books.length(); i++) {
                    Book b = bookOf(books.optJSONObject(i));
                    if (b != null) s.books.add(b);
                }
                replay(s, loadEvents(c).pending);
                return s;
            } catch (Exception e) {
                return null; // 镜像损坏不崩：空状态等 App 下次启动重发
            }
        }
    }

    /**
     * 存镜像并刷新全部小部件。冲突闸口：来件 ackSeq 小于已存镜像水位或
     * 事件队列已确认水位 = 对账前/旧会话的过期镜像，直接丢弃——它一旦落盘，
     * 已 ack 清除的小部件动作就找不回来了。JS 侧启动/回前台先对账再发镜像，
     * 正常路径不会触发这道闸。校验不过（非 v1 / 无 books）同样丢弃，旧镜像保留。
     */
    public static void saveMirror(Context c, String json) {
        if (c == null || json == null || json.isEmpty()) return;
        boolean saved = false;
        synchronized (LOCK) {
            try {
                JSONObject m = new JSONObject(json);
                if (m.optInt("v", -1) != 1 || !(m.opt("books") instanceof JSONArray)) return;
                long incoming = Math.max(0, m.optLong("ackSeq", 0));
                long floor = Math.max(mirrorAckSeq(c), loadEvents(c).ackSeq);
                if (incoming < floor) return;
                saved = atomicWrite(file(c, "mirror.json"), json);
            } catch (Exception ignored) {
                // 坏镜像不落盘、不崩桥线程；旧镜像与事件队列照常可用
            }
        }
        if (saved) {
            try {
                YehangWidgetProvider.refreshAll(c.getApplicationContext());
            } catch (Exception ignored) {
                // 没有小部件/系统未就绪时刷新失败无碍，下次更新自然读新镜像
            }
        }
    }

    // ---------------------------------------------------------------- 事件队列

    /**
     * 给 JS 对账的 JSON：{"ackSeq":水位,"pending":[...]}。
     * 水位取事件队列与已存镜像之大——JS 新会话靠它把 ackSeq 抬回真值
     * （从 0 起算的新镜像会被 saveMirror 当旧镜像丢弃），也靠它跳过
     * 镜像已含、只是 ack 没清掉的补丁。无队列时 pending 为空数组。
     */
    public static String pendingJson(Context c) {
        synchronized (LOCK) {
            try {
                Events ev = loadEvents(c);
                JSONObject out = new JSONObject();
                out.put("ackSeq", Math.max(ev.ackSeq, mirrorAckSeq(c)));
                out.put("pending", ev.pending);
                return out.toString();
            } catch (Exception e) {
                return "{\"ackSeq\":0,\"pending\":[]}";
            }
        }
    }

    /** JS 已把 seq 及以前补丁存进书库：清除并抬水位。重复 ack / 旧 seq 无副作用。 */
    public static void ack(Context c, long seq) {
        if (c == null || seq <= 0) return;
        synchronized (LOCK) {
            try {
                Events ev = loadEvents(c);
                ev.ackSeq = Math.max(ev.ackSeq, seq);
                ev.nextSeq = Math.max(ev.nextSeq, seq + 1);
                JSONArray kept = new JSONArray();
                for (int i = 0; i < ev.pending.length(); i++) {
                    JSONObject p = ev.pending.optJSONObject(i);
                    if (p != null && p.optLong("seq", 0) > seq) kept.put(p);
                }
                ev.pending = kept;
                saveEvents(c, ev);
            } catch (Exception ignored) {
                // ack 没写成：补丁留队，下次对账重放（绝对值幂等）或被水位跳过
            }
        }
    }

    /** 分配 seq/ts 后入队，返回 seq；写盘失败返回 -1（调用方不要假装动作已发生）。 */
    public static long recordPatch(Context c, JSONObject patch) {
        if (c == null || patch == null) return -1;
        synchronized (LOCK) {
            try {
                Events ev = loadEvents(c);
                long seq = Math.max(ev.nextSeq, ev.ackSeq + 1);
                patch.put("seq", seq);
                patch.put("ts", System.currentTimeMillis());
                ev.pending.put(patch);
                ev.nextSeq = seq + 1;
                return saveEvents(c, ev) ? seq : -1;
            } catch (Exception e) {
                return -1;
            }
        }
    }

    // ---------------------------------------------------------------- 重放

    /**
     * 未确认补丁叠到镜像视图上，规则与 JS widgetApplyPatches 同口径：
     * seq 不大于镜像水位的跳过（镜像已含，再放会盖掉 App 后来的改动）；
     * 已读只置 true；喜欢绝对值；current 存在才整组采纳 current/book/history
     * （书以条目实际所在为准，history 过滤不存在 id）；不存在的项逐项跳过。
     * last（顺序阅读位置）Snapshot 不带、原生不用，只留给 JS 对账。
     */
    private static void replay(Snapshot s, JSONArray pending) {
        Map<String, Ref> byId = new HashMap<>();
        for (Book b : s.books) {
            for (int i = 0; i < b.entries.size(); i++) byId.put(b.entries.get(i).id, new Ref(b, b.entries.get(i), i));
        }
        List<JSONObject> list = new ArrayList<>();
        for (int i = 0; i < pending.length(); i++) {
            JSONObject p = pending.optJSONObject(i);
            if (p != null && p.has("seq")) list.add(p);
        }
        list.sort((a, b) -> Long.compare(a.optLong("seq", 0), b.optLong("seq", 0)));
        for (JSONObject p : list) {
            if (p.optLong("seq", 0) <= s.ackSeq) continue;
            JSONArray read = p.optJSONArray("read");
            if (read != null) {
                for (int i = 0; i < read.length(); i++) {
                    JSONArray q = read.optJSONArray(i);
                    if (q == null || !q.optBoolean(1, false)) continue;
                    Ref r = byId.get(q.optString(0, ""));
                    if (r != null) r.entry.read = true;
                }
            }
            JSONArray liked = p.optJSONArray("liked");
            if (liked != null) {
                for (int i = 0; i < liked.length(); i++) {
                    JSONArray q = liked.optJSONArray(i);
                    if (q == null || !(q.opt(1) instanceof Boolean)) continue;
                    Ref r = byId.get(q.optString(0, ""));
                    if (r != null) r.entry.liked = q.optBoolean(1, false);
                }
            }
            String current = str(p, "current", null);
            Ref r = current == null ? null : byId.get(current);
            if (r != null) {
                s.currentId = r.entry.id;
                s.bookId = r.book.id;
                JSONArray h = p.optJSONArray("history");
                if (h != null) {
                    List<String> kept = new ArrayList<>();
                    for (int i = 0; i < h.length(); i++) {
                        String id = h.optString(i, "");
                        if (byId.containsKey(id)) kept.add(id);
                    }
                    s.history = kept.size() > 500
                            ? new ArrayList<>(kept.subList(kept.size() - 500, kept.size())) : kept;
                }
            }
        }
    }

    // ---------------------------------------------------------------- 解析

    private static Book bookOf(JSONObject o) {
        if (o == null) return null;
        String id = str(o, "id", null);
        if (id == null || id.isEmpty()) return null;
        Book b = new Book();
        b.id = id;
        b.title = str(o, "title", "");
        b.author = str(o, "author", "");
        b.demo = o.optBoolean("demo", false);
        int color = o.optInt("color", 0);
        b.color = color >= 0 && color <= 7 ? color : 0;
        JSONObject g = o.optJSONObject("gaiji");
        b.gaiji = g != null ? g : new JSONObject();
        JSONArray entries = o.optJSONArray("entries");
        if (entries != null) {
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < entries.length(); i++) {
                Entry e = entryOf(entries.optJSONObject(i));
                if (e != null && seen.add(e.id)) b.entries.add(e);
            }
        }
        return b;
    }

    private static Entry entryOf(JSONObject o) {
        if (o == null) return null;
        String id = str(o, "id", null);
        if (id == null || id.isEmpty() || !(o.opt("text") instanceof String)) return null;
        Entry e = new Entry();
        e.id = id;
        e.section = str(o, "section", "原文");
        e.head = str(o, "head", "");
        e.kind = str(o, "kind", "none");
        e.cont = str(o, "cont", "");
        e.text = str(o, "text", "");
        e.part = Math.max(0, o.optInt("part", 0));
        e.parts = Math.max(0, o.optInt("parts", 0));
        e.pinyin = pairs(o.optJSONArray("pinyin"));
        e.gaiji = pairs(o.optJSONArray("gaiji"));
        e.headGaiji = pairs(o.optJSONArray("headGaiji"));
        e.read = o.optBoolean("read", false);
        e.liked = o.optBoolean("liked", false);
        return e;
    }

    private static Map<Integer, String> pairs(JSONArray a) {
        Map<Integer, String> out = new HashMap<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            JSONArray q = a.optJSONArray(i);
            if (q == null || q.length() < 2) continue;
            Object idx = q.opt(0);
            Object val = q.opt(1);
            if (idx instanceof Number && val instanceof String && !((String) val).isEmpty()) {
                int at = ((Number) idx).intValue();
                if (at >= 0) out.put(at, (String) val);
            }
        }
        return out;
    }

    private static List<String> strings(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a == null) return out;
        for (int i = 0; i < a.length(); i++) {
            Object v = a.opt(i);
            if (v instanceof String) out.add((String) v);
        }
        return out.size() > 500 ? new ArrayList<>(out.subList(out.size() - 500, out.size())) : out;
    }

    /** optString 会把 JSON null 念成 "null"，字符串字段一律走这里。 */
    static String str(JSONObject o, String key, String fallback) {
        Object v = o == null ? null : o.opt(key);
        return v instanceof String ? (String) v : fallback;
    }

    private static String modeOf(String mode) {
        return "random".equals(mode) || "mixed".equals(mode) || "review".equals(mode)
                ? mode : "sequence";
    }

    // ---------------------------------------------------------------- 事件文件

    private static final class Events {
        long nextSeq = 1;
        long ackSeq = 0;
        JSONArray pending = new JSONArray();
    }

    /**
     * events.json = {nextSeq, ackSeq, pending}。ackSeq 是定版 schema 之外
     * 多存的水位：pending 清空后只靠 nextSeq 反推水位，队列一损坏重建就会
     * 复用旧 seq、或让 JS 新会话的水位归零。文件不存在/损坏时水位从已存
     * 镜像 ackSeq 起算；损坏原文件改名保留副本，不静默覆盖。
     * 调用方须已持 LOCK。
     */
    private static Events loadEvents(Context c) {
        Events ev = new Events();
        File f = file(c, "events.json");
        String raw = readUtf8(f);
        if (raw == null || raw.isEmpty()) {
            ev.ackSeq = mirrorAckSeq(c);
            ev.nextSeq = ev.ackSeq + 1;
            return ev;
        }
        try {
            JSONObject o = new JSONObject(raw);
            ev.ackSeq = Math.max(0, o.optLong("ackSeq", 0));
            JSONArray p = o.optJSONArray("pending");
            if (p != null) ev.pending = p;
            long maxSeq = ev.ackSeq;
            for (int i = 0; i < ev.pending.length(); i++) {
                JSONObject q = ev.pending.optJSONObject(i);
                if (q != null) maxSeq = Math.max(maxSeq, q.optLong("seq", 0));
            }
            ev.nextSeq = Math.max(o.optLong("nextSeq", 1), maxSeq + 1);
            return ev;
        } catch (Exception e) {
            quarantine(f);
            Events fresh = new Events();
            fresh.ackSeq = mirrorAckSeq(c);
            fresh.nextSeq = fresh.ackSeq + 1;
            return fresh;
        }
    }

    private static boolean saveEvents(Context c, Events ev) {
        try {
            JSONObject o = new JSONObject();
            o.put("nextSeq", ev.nextSeq);
            o.put("ackSeq", ev.ackSeq);
            o.put("pending", ev.pending);
            return atomicWrite(file(c, "events.json"), o.toString());
        } catch (Exception e) {
            return false;
        }
    }

    /** 只读镜像文件头取水位（JS 把 ackSeq 放在 v/generatedAt 之后），不整份解析数 MB。 */
    private static long mirrorAckSeq(Context c) {
        File f = file(c, "mirror.json");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n = in.read(buf);
            if (n <= 0) return 0;
            Matcher m = ACK_SEQ.matcher(new String(buf, 0, n, StandardCharsets.UTF_8));
            return m.find() ? Long.parseLong(m.group(1)) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- 文件（与 WidgetEngine 共用）

    static File file(Context c, String name) {
        File dir = new File(c.getFilesDir(), "widget");
        if (!dir.isDirectory()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return new File(dir, name);
    }

    static String readUtf8(File f) {
        if (f == null || !f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /** tmp + fsync + rename：读方永远只看到旧整份或新整份。调用方须已持 LOCK。 */
    static boolean atomicWrite(File f, String text) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        } catch (IOException e) {
            return false;
        }
        if (tmp.renameTo(f)) return true;
        // 个别文件系统 rename 不覆盖已有目标时的兜底（非原子，但只在同锁内发生）
        if (f.exists() && !f.delete()) return false;
        return tmp.renameTo(f);
    }

    static void quarantine(File f) {
        try {
            File kept = new File(f.getParentFile(),
                    f.getName().replace(".json", "") + ".corrupt-" + System.currentTimeMillis() + ".json");
            //noinspection ResultOfMethodCallIgnored
            f.renameTo(kept);
        } catch (Exception ignored) {
        }
    }
}
