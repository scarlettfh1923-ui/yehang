package com.yehang.reader;

import android.content.Context;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 桌面小部件导航引擎：模式池 / 上一则 / 下一则 / 喜欢 / 已读判定 / 页状态。
 *
 * 规则逐条照 App 现行实现（index.html 的 pool/planNext/prevRef/commitTurn/
 * readThresholdMs），小部件不另立一套：混读 = 非样书全书，温故 = 全部喜欢，
 * 顺序/随机 = 当前书；随机/混读从未读且非当前抽，抽完为 null；其余池中
 * 下一个，书末为 null；上一则先认 history 倒序第一个非当前，否则池中前一个。
 * 动作只写绝对值补丁进 WidgetStore 事件队列，并就地改传入的 Snapshot，
 * 调用方不必重 load 就能 current(s) 拿到新落点（重 load 结果一致）。
 *
 * 与 App 的已知微差（明说，不假装一致）：
 * - App 下一则提前 plan 并预告，小部件无预告，点按时才抽；nextRef 随机
 *   每次调用可不同，Provider 只许在点按处理里调，渲染时调会白抽。
 * - App 后退留 forwardOverride（再前进回原则），它不进存档，小部件也没有：
 *   随机/混读后退再前进是重新抽，不保证回刚才那则。
 * - 已读阈值按镜像显示正文计（不含条头），且 Java Character.isLetterOrDigit
 *   只含 L* 与 Nd，JS count 的 \p{N} 还含 Nl/No（如 ²、Ⅷ）；古籍正文差
 *   多半只是条头几个字，阈值差一秒上下，钳制区间同为 3–180 秒。
 */
public final class WidgetEngine {
    private WidgetEngine() {}

    // ---------------------------------------------------------------- 模式池

    public static List<WidgetStore.Ref> pool(WidgetStore.Snapshot s) {
        List<WidgetStore.Ref> out = new ArrayList<>();
        if (s == null) return out;
        if ("mixed".equals(s.mode)) {
            for (WidgetStore.Book b : s.books) if (!b.demo) addBook(out, b);
        } else if ("review".equals(s.mode)) {
            for (WidgetStore.Book b : s.books) {
                for (int i = 0; i < b.entries.size(); i++) {
                    if (b.entries.get(i).liked) out.add(new WidgetStore.Ref(b, b.entries.get(i), i));
                }
            }
        } else {
            WidgetStore.Book b = currentBook(s);
            if (b != null) addBook(out, b);
        }
        return out;
    }

    /** 池内 current，否则全库找（池外钉住的则），否则池首个未读/首个，空池 null。 */
    public static WidgetStore.Ref current(WidgetStore.Snapshot s) {
        if (s == null) return null;
        List<WidgetStore.Ref> p = pool(s);
        for (WidgetStore.Ref r : p) if (r.entry.id.equals(s.currentId)) return r;
        WidgetStore.Ref anywhere = find(s, s.currentId);
        if (anywhere != null) return anywhere;
        for (WidgetStore.Ref r : p) if (!r.entry.read) return r;
        return p.isEmpty() ? null : p.get(0);
    }

    /** null = 书末/抽完。随机/混读每次调用可不同，只在点按时调。 */
    public static WidgetStore.Ref nextRef(WidgetStore.Snapshot s, WidgetStore.Ref ref) {
        if (s == null || ref == null) return null;
        List<WidgetStore.Ref> p = pool(s);
        if ("random".equals(s.mode) || "mixed".equals(s.mode)) {
            List<WidgetStore.Ref> c = new ArrayList<>();
            for (WidgetStore.Ref r : p) {
                if (!r.entry.read && !r.entry.id.equals(ref.entry.id)) c.add(r);
            }
            return c.isEmpty() ? null : c.get(ThreadLocalRandom.current().nextInt(c.size()));
        }
        int i = indexIn(p, ref.entry.id);
        if (i >= 0) return i + 1 < p.size() ? p.get(i + 1) : null;
        // 池外则（App planNext 同口径）：池中第一个非当前
        for (WidgetStore.Ref r : p) if (!r.entry.id.equals(ref.entry.id)) return r;
        return null;
    }

    public static WidgetStore.Ref prevRef(WidgetStore.Snapshot s, WidgetStore.Ref ref) {
        if (s == null || ref == null) return null;
        for (int i = s.history.size() - 1; i >= 0; i--) {
            WidgetStore.Ref h = find(s, s.history.get(i));
            if (h != null && !h.entry.id.equals(ref.entry.id)) return h;
        }
        List<WidgetStore.Ref> p = pool(s);
        int i = indexIn(p, ref.entry.id);
        return i > 0 ? p.get(i - 1) : null;
    }

    // ---------------------------------------------------------------- 动作（写补丁）

    /**
     * 前进一则。false = 无下一则（书末/抽完）或补丁没写成；无下一则但
     * markRead 成立时仍把本则已读单独入队——最后一则读完点下一则，
     * 已读不能因为没下文就丢（App 靠停留计时器标，小部件没有计时器）。
     * markRead 由调用方按 shouldMarkRead 给，快速连点传 false 就不记已读。
     */
    public static boolean goNext(Context c, WidgetStore.Snapshot s, WidgetStore.Ref from, boolean markRead) {
        if (c == null || s == null || from == null) return false;
        WidgetStore.Ref target = nextRef(s, from);
        if (target == null) {
            if (markRead && !from.entry.read) {
                try {
                    JSONObject p = new JSONObject();
                    p.put("read", pairs(from.entry.id, true));
                    p.put("liked", new JSONArray());
                    p.put("last", JSONObject.NULL);
                    if (WidgetStore.recordPatch(c, p) > 0) from.entry.read = true;
                } catch (Exception ignored) {
                }
            }
            return false;
        }
        List<String> history = new ArrayList<>(s.history);
        history.add(from.entry.id);
        if (history.size() > 500) history = new ArrayList<>(history.subList(history.size() - 500, history.size()));
        JSONObject p = turnPatch(s, target, history, markRead ? from.entry.id : null, 0);
        if (p == null || WidgetStore.recordPatch(c, p) <= 0) return false;
        if (markRead) from.entry.read = true;
        land(s, target, history);
        return true;
    }

    /** 后退一则：不取消已读（与 App 一致）。history 修剪照 commitTurn 原样。 */
    public static boolean goPrev(Context c, WidgetStore.Snapshot s, WidgetStore.Ref from) {
        if (c == null || s == null || from == null) return false;
        WidgetStore.Ref target = prevRef(s, from);
        if (target == null) return false;
        List<String> history = new ArrayList<>(s.history);
        while (!history.isEmpty()
                && !history.get(history.size() - 1).equals(target.entry.id)
                && find(s, history.get(history.size() - 1)) == null) {
            history.remove(history.size() - 1);
        }
        if (!history.isEmpty() && history.get(history.size() - 1).equals(target.entry.id)) {
            history.remove(history.size() - 1);
        }
        // ratio=1 照 App：上一则落到则尾（prevDesc scroll='bottom'）。
        // 小部件页状态另按条目存，不受这个 ratio 影响。
        JSONObject p = turnPatch(s, target, history, null, 1);
        if (p == null || WidgetStore.recordPatch(c, p) <= 0) return false;
        land(s, target, history);
        return true;
    }

    /** 只写喜欢绝对值，不带 current/history：点喜欢不该顺带改阅读位置。 */
    public static void toggleLike(Context c, WidgetStore.Snapshot s, WidgetStore.Ref ref) {
        if (c == null || s == null || ref == null) return;
        boolean next = !ref.entry.liked;
        try {
            JSONObject p = new JSONObject();
            p.put("read", new JSONArray());
            p.put("liked", pairs(ref.entry.id, next));
            p.put("last", JSONObject.NULL);
            if (WidgetStore.recordPatch(c, p) > 0) ref.entry.liked = next;
        } catch (Exception ignored) {
        }
    }

    private static JSONObject turnPatch(WidgetStore.Snapshot s, WidgetStore.Ref target,
                                        List<String> history, String readId, double ratio) {
        try {
            JSONObject p = new JSONObject();
            p.put("current", target.entry.id);
            p.put("book", target.book.id);
            JSONArray h = new JSONArray();
            for (String id : history) h.put(id);
            p.put("history", h);
            p.put("read", readId == null ? new JSONArray() : pairs(readId, true));
            p.put("liked", new JSONArray());
            if ("sequence".equals(s.mode)) {
                JSONObject last = new JSONObject();
                last.put("bookId", target.book.id);
                last.put("id", target.entry.id);
                last.put("ratio", ratio);
                p.put("last", last);
            } else {
                p.put("last", JSONObject.NULL);
            }
            return p;
        } catch (Exception e) {
            return null;
        }
    }

    private static JSONArray pairs(String id, boolean value) throws Exception {
        JSONArray q = new JSONArray();
        q.put(id);
        q.put(value);
        JSONArray out = new JSONArray();
        out.put(q);
        return out;
    }

    private static void land(WidgetStore.Snapshot s, WidgetStore.Ref target, List<String> history) {
        s.currentId = target.entry.id;
        s.bookId = target.book.id;
        s.history = history;
    }

    // ---------------------------------------------------------------- 已读判定

    /**
     * 记本则首次显示时间（单槽：全部小部件看同一则）。同则重渲染/续读
     * 翻页不重置，停留从第一次露面起算；换则才起新表——隔天回来重看
     * 同一则时槽里若还是它，停留会按墙钟算满（小部件无前台概念，
     * 这是与 App 前台累计的已知差别：桌面放一夜，点下一则会记已读）。
     * Provider 每次渲染当前则都应调它，shouldMarkRead 才有表可读。
     */
    public static void noteShown(Context c, String entryId) {
        if (c == null || entryId == null) return;
        synchronized (WidgetStore.LOCK) {
            JSONObject st = loadState(c);
            JSONObject shown = st.optJSONObject("shown");
            long now = System.currentTimeMillis();
            if (shown != null && entryId.equals(WidgetStore.str(shown, "entryId", null))
                    && shown.optLong("at", 0) > 0 && shown.optLong("at", 0) <= now) {
                return; // 同则且表正常：不重置、不写盘
            }
            try {
                JSONObject next = new JSONObject();
                next.put("entryId", entryId);
                next.put("at", now);
                st.put("shown", next);
                saveState(c, st);
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * autoRead 开、到过末页（lastPage 由分页方给）、自首次显示起停留够
     * 阈值，才记已读；快速连点不够阈值，与 App 一致。无显示记录返回
     * false（先 noteShown 再判定）。已是已读返回 false，无须再写补丁。
     */
    public static boolean shouldMarkRead(Context c, WidgetStore.Snapshot s, WidgetStore.Entry e, boolean lastPage) {
        if (c == null || s == null || e == null || !s.autoRead || !lastPage || e.read) return false;
        long at;
        synchronized (WidgetStore.LOCK) {
            JSONObject shown = loadState(c).optJSONObject("shown");
            if (shown == null || !e.id.equals(WidgetStore.str(shown, "entryId", null))) return false;
            at = shown.optLong("at", 0);
        }
        if (at <= 0) return false;
        return System.currentTimeMillis() - at >= readThresholdMs(e.text);
    }

    /** 同 App readThresholdMs：max(3, min(180, 字数/5)) 秒；字数口径微差见类注释。 */
    private static long readThresholdMs(String text) {
        long n = 0;
        if (text != null) {
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                if (Character.isLetterOrDigit(cp)) n++;
                i += Character.charCount(cp);
            }
        }
        return (long) (Math.max(3, Math.min(180, n / 5.0)) * 1000);
    }

    // ---------------------------------------------------------------- 页状态

    /** 按 appWidgetId 存（条目+页）；条目变了自动回 0，不必先 clear。 */
    public static int getPage(Context c, int appWidgetId, String entryId) {
        if (c == null || entryId == null) return 0;
        synchronized (WidgetStore.LOCK) {
            JSONObject pages = loadState(c).optJSONObject("pages");
            JSONObject p = pages == null ? null : pages.optJSONObject(String.valueOf(appWidgetId));
            if (p == null || !entryId.equals(WidgetStore.str(p, "entryId", null))) return 0;
            return Math.max(0, p.optInt("page", 0));
        }
    }

    public static void setPage(Context c, int appWidgetId, String entryId, int page) {
        if (c == null || entryId == null) return;
        synchronized (WidgetStore.LOCK) {
            try {
                JSONObject st = loadState(c);
                JSONObject pages = st.optJSONObject("pages");
                if (pages == null) {
                    pages = new JSONObject();
                    st.put("pages", pages);
                }
                JSONObject old = pages.optJSONObject(String.valueOf(appWidgetId));
                if (old != null && entryId.equals(WidgetStore.str(old, "entryId", null))
                        && old.optInt("page", 0) == Math.max(0, page)) return; // 同值不写盘
                JSONObject p = new JSONObject();
                p.put("entryId", entryId);
                p.put("page", Math.max(0, page));
                pages.put(String.valueOf(appWidgetId), p);
                saveState(c, st);
            } catch (Exception ignored) {
            }
        }
    }

    public static void clearPage(Context c, int appWidgetId) {
        if (c == null) return;
        synchronized (WidgetStore.LOCK) {
            JSONObject st = loadState(c);
            JSONObject pages = st.optJSONObject("pages");
            if (pages == null || !pages.has(String.valueOf(appWidgetId))) return;
            pages.remove(String.valueOf(appWidgetId));
            saveState(c, st);
        }
    }

    // ---------------------------------------------------------------- 内部

    private static void addBook(List<WidgetStore.Ref> out, WidgetStore.Book b) {
        for (int i = 0; i < b.entries.size(); i++) out.add(new WidgetStore.Ref(b, b.entries.get(i), i));
    }

    private static WidgetStore.Book currentBook(WidgetStore.Snapshot s) {
        for (WidgetStore.Book b : s.books) if (b.id.equals(s.bookId)) return b;
        return s.books.isEmpty() ? null : s.books.get(0);
    }

    private static WidgetStore.Ref find(WidgetStore.Snapshot s, String id) {
        if (id == null) return null;
        for (WidgetStore.Book b : s.books) {
            for (int i = 0; i < b.entries.size(); i++) {
                if (b.entries.get(i).id.equals(id)) return new WidgetStore.Ref(b, b.entries.get(i), i);
            }
        }
        return null;
    }

    private static int indexIn(List<WidgetStore.Ref> p, String id) {
        for (int i = 0; i < p.size(); i++) if (p.get(i).entry.id.equals(id)) return i;
        return -1;
    }

    /** widget_state.json = {shown:{entryId,at}, pages:{widgetId:{entryId,page}}}。须已持 LOCK。 */
    private static JSONObject loadState(Context c) {
        File f = WidgetStore.file(c, "widget_state.json");
        String raw = WidgetStore.readUtf8(f);
        if (raw == null || raw.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            WidgetStore.quarantine(f); // 页码/计时丢了可重来，副本留着查因
            return new JSONObject();
        }
    }

    private static void saveState(Context c, JSONObject st) {
        WidgetStore.atomicWrite(WidgetStore.file(c, "widget_state.json"), st.toString());
    }
}
