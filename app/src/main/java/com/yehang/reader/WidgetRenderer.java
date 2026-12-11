package com.yehang.reader;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.util.Base64;
import android.util.DisplayMetrics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 夜航桌面小部件的原生册页绘制器（设计定版 R2）。
 *
 * 整页（书脊／纸面／卷类／小标题／正文／注音／外字图／细轨／脚线／动作带文字与心形）
 * 画成一张实际尺寸的位图；点按热区是 RemoteViews 里的真控件（见
 * res/layout/yehang_widget.xml），视觉字只在位图里画一次，不重影，状态换字靠重画。
 *
 * 坐标全程用 dp，Canvas 先按 density 缩放；字号用 sp（乘字体缩放，夹在 0.85–1.30，
 * 免得系统大字体把小部件撑到不可用）。正文逐码点量测断行：注音／外字图下标是
 * JS Array.from 的码点下标，这里同样按码点走，绝不用 char 下标。
 */
public final class WidgetRenderer {
    private WidgetRenderer() {}

    // ---- 色彩：八套撞色逐字抄自 assets/index.html 的 COLORS（INK=#1c1c19, PAPER=#faf8f2）----
    // 每行 f, c, oc, df, dc, doc, dft, dr（tint 小部件用不上，不抄）
    private static final String[][] COLORS = {
        {"#1e3a8a","#f5b800","#1c1c19","#2344a1","#ffc515","#1c1c19","#8fa6e8","#3d62c8"}, // 群青 × 藤黄
        {"#0b4a38","#cf2f16","#faf8f2","#0e5c44","#f04a2a","#faf8f2","#7fc4ab","#1d8a68"}, // 墨绿 × 朱红
        {"#471a5e","#14b39a","#10201c","#582074","#0ed8b8","#1c1c19","#c39ae0","#8f42b5"}, // 绛紫 × 湖绿
        {"#7c1d12","#2f5bff","#faf8f2","#942316","#5f7dff","#faf8f2","#e89a86","#c03a24"}, // 绛红 × 钴蓝
        {"#0f3b4d","#ff6a00","#1c1c19","#144d64","#ff7c1f","#1c1c19","#7fb8cc","#1f6f8f"}, // 靛青 × 橘
        {"#57102e","#a6c619","#1c1c19","#6f143b","#c3eb12","#1c1c19","#e08bb0","#b82a64"}, // 深梅 × 青柠
        {"#4a2610","#22a7c9","#1c1c19","#613215","#24bee5","#1c1c19","#d8a878","#a05e26"}, // 赭棕 × 天青
        {"#26224d","#cc2560","#faf8f2","#302b60","#ef4a7d","#faf8f2","#a49ee0","#6057c9"}, // 黛紫 × 玫红
    };

    private static final class Theme {
        boolean dark;
        int paper, ink, body, muted, faint, line, ctrl, sub;
        int f, c, oc, ftext, rule;
    }

    private static Theme theme(boolean dark, int colorIdx) {
        Theme t = new Theme();
        t.dark = dark;
        // 纸面令牌同工程 :root / body.dark
        if (!dark) {
            t.paper = Color.parseColor("#faf8f2"); t.ink = Color.parseColor("#1c1c19");
            t.body = Color.parseColor("#22221e");  t.muted = Color.parseColor("#85857b");
            t.faint = Color.parseColor("#8a8a80"); t.line = Color.parseColor("#ddd9cc");
            t.ctrl = Color.parseColor("#3a3a34");  t.sub = Color.parseColor("#5c5c54");
        } else {
            t.paper = Color.parseColor("#171713"); t.ink = Color.parseColor("#e6e1d2");
            t.body = Color.parseColor("#e9e4d4");  t.muted = Color.parseColor("#8d897b");
            t.faint = Color.parseColor("#8d897b"); t.line = Color.parseColor("#33322b");
            t.ctrl = Color.parseColor("#c9c4b2");  t.sub = Color.parseColor("#9a968a");
        }
        int i = colorIdx % 8; if (i < 0) i = 0; // 同工程 colorOf
        String[] c = COLORS[i];
        t.f = Color.parseColor(dark ? c[3] : c[0]);
        t.c = Color.parseColor(dark ? c[4] : c[1]);
        t.oc = Color.parseColor(dark ? c[5] : c[2]);
        t.ftext = dark ? Color.parseColor(c[6]) : t.f;
        t.rule = dark ? Color.parseColor(c[7]) : t.f;
        return t;
    }

    // ---- 定版几何（dp / sp，设计稿 R2）----
    private static final float SPINE = 36f;       // 左书脊整高
    private static final float PROG_W = 4f;       // 交界撞色细进度线
    private static final float PAD_L = 18f, PAD_R = 16f, PAD_T = 15f;
    private static final float KICK_H = 19f;
    private static final float ACTIONS_H = 52f;   // 脚线下动作带
    private static final float BODY_SP = 16f, BODY_LH = 1.92f;
    private static final float BODY_BOTTOM_RESERVE = 8f; // 正文区底留白（细轨 bottom:8 同口径）

    static final class Line {
        int s, e; boolean paraEnd;
        Line(int s, int e, boolean paraEnd) { this.s = s; this.e = e; this.paraEnd = paraEnd; }
    }

    /** 一则在某个实际尺寸下的排版结果：页数与续读、页眉、细轨共用同一份，不各算各的。 */
    public static final class Layout {
        public int pages = 1;
        int w, h;
        float fs, textX, textW, bodyTop, bodyBottom, lineH, ruleTop, headTop, contTop;
        int cap = 1;
        int[] cps = new int[0];
        float[] widths = new float[0];
        int[] headCps = new int[0];
        List<Line> headLines = new ArrayList<>();
        boolean headTruncated;
        List<List<Line>> pageLines = new ArrayList<>();
    }

    private static float fontScale(Context ctx) {
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        float fs = dm.density > 0 ? dm.scaledDensity / dm.density : 1f;
        return Math.max(0.85f, Math.min(1.30f, fs));
    }

    private static Paint paint(Typeface tf, float sp, float fs, int color) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(tf);
        p.setTextSize(sp * fs);
        p.setColor(color);
        return p;
    }
    private static Typeface serif()     { return Typeface.create("serif", Typeface.NORMAL); }
    private static Typeface serifBold() { return Typeface.create("serif", Typeface.BOLD); }
    private static Typeface sans()      { return Typeface.create("sans-serif", Typeface.NORMAL); }
    private static Typeface sansBold()  { return Typeface.create("sans-serif", Typeface.BOLD); }

    private static String str(int cp) { return new String(Character.toChars(cp)); }
    private static int[] cpsOf(String s) { return s == null ? new int[0] : s.codePoints().toArray(); }
    private static String nn(String s) { return s == null ? "" : s; }

    /** 带字距的量测／绘制（字距单位 dp，逐码点；不用 Paint.setLetterSpacing，量画同口径）。 */
    private static float measureTracked(Paint p, String s, float track) {
        int[] cps = cpsOf(s);
        float w = 0;
        for (int i = 0; i < cps.length; i++) {
            w += p.measureText(str(cps[i]));
            if (i < cps.length - 1) w += track;
        }
        return w;
    }
    private static float drawTracked(Canvas cv, Paint p, String s, float x, float baseline, float track) {
        int[] cps = cpsOf(s);
        float cx = x;
        for (int i = 0; i < cps.length; i++) {
            String ch = str(cps[i]);
            cv.drawText(ch, cx, baseline, p);
            cx += p.measureText(ch) + (i < cps.length - 1 ? track : 0);
        }
        return cx - x;
    }
    private static String ellipsize(Paint p, String s, float track, float maxW) {
        if (maxW <= 0) return "";
        if (measureTracked(p, s, track) <= maxW) return s;
        int[] cps = cpsOf(s);
        StringBuilder b = new StringBuilder();
        for (int cp : cps) {
            String next = b.toString() + str(cp);
            if (measureTracked(p, next + "…", track) > maxW) break;
            b.append(str(cp));
        }
        return b.length() == 0 ? "…" : b.toString() + "…";
    }

    // ---- 断行 ----

    private static boolean isClosing(int cp) {
        // 闭合标点不落行首
        return "。！？；：、，．…—·」』）〕】》〉”’％%.,!?;:)]}".indexOf(cp) >= 0;
    }
    private static boolean isOpening(int cp) {
        return "「『（〔【《〈“‘([{".indexOf(cp) >= 0;
    }
    private static boolean isAsciiWord(int cp) {
        return (cp >= '0' && cp <= '9') || (cp >= 'A' && cp <= 'Z') || (cp >= 'a' && cp <= 'z') || cp == '-';
    }

    /**
     * 逐码点贪心断行。闭合标点挤不进本行就回退一字陪它下行（同浏览器避头尾，
     * 不悬挂、不压缩字距），
     * 开引号不留在行尾，ASCII 词能整词下移就不劈词；换行符结束一段、连续空行折叠。
     */
    static List<Line> breakLines(int[] cps, float[] widths, int s, int e, float textW) {
        List<Line> out = new ArrayList<>();
        int i = s;
        while (i < e) {
            if (cps[i] == '\n' || cps[i] == '\r') { i++; continue; }
            int j = i; float w = 0;
            while (j < e && cps[j] != '\n' && cps[j] != '\r') {
                if (j > i && w + widths[j] > textW + 0.5f) break;
                w += widths[j]; j++;
            }
            if (j < e && cps[j] != '\n' && cps[j] != '\r') {
                if (isClosing(cps[j]) && j > i + 1) {
                    j--; // 闭合标点不落行首：前一字陪它下行
                    while (j > i + 1 && isOpening(cps[j - 1])) j--;
                } else if (!isClosing(cps[j])) {
                    if (j > i && isAsciiWord(cps[j - 1]) && isAsciiWord(cps[j])) {
                        int k = j;
                        while (k > i && isAsciiWord(cps[k - 1])) k--;
                        if (k > i) j = k;
                    }
                    while (j > i + 1 && isOpening(cps[j - 1])) j--;
                }
            }
            if (j <= i) j = i + 1;
            boolean paraEnd = j >= e || cps[j] == '\n' || cps[j] == '\r';
            out.add(new Line(i, j, paraEnd));
            i = j;
        }
        if (out.isEmpty()) out.add(new Line(s, s, true));
        return out;
    }

    /** 切分点（exclusive）：level 0 句读（。！？… 及段尾），level 1 再加分号／冒号／逗号／顿号。 */
    static List<Integer> breakPoints(int[] cps, int s, int e, int level) {
        List<Integer> pts = new ArrayList<>();
        int i = s;
        while (i < e) {
            int cp = cps[i];
            boolean hit = cp == '\n' || "。！？…".indexOf(cp) >= 0
                    || (level >= 1 && "；：，、".indexOf(cp) >= 0);
            i++;
            if (hit) {
                while (i < e && "…」』）〕】》〉”’".indexOf(cps[i]) >= 0) i++; // 引号括号跟句走
                if (i > s && (pts.isEmpty() || pts.get(pts.size() - 1) != i)) pts.add(i);
            }
        }
        if (pts.isEmpty() || pts.get(pts.size() - 1) != e) pts.add(e);
        return pts;
    }

    /**
     * 纯分页：输入码点／字宽／行宽／每页行数，输出每页 [起, 止)。
     * 原条目完整、只在视口里分页：句读优先、不为塞满断句；单句超一页才在分号逗号后断；
     * 单个分句还超一页才硬断行。末页孤行尽量回拉一整句，拉不动再回拉一行。
     */
    static List<int[]> paginate(int[] cps, float[] widths, int s, int e, float textW, int cap) {
        List<int[]> pages = new ArrayList<>();
        if (cap < 1) cap = 1;
        int i = s;
        while (i < e) {
            int pageEnd = -1;
            for (int level = 0; level <= 1 && pageEnd < 0; level++) {
                int best = -1;
                for (int pt : breakPoints(cps, i, e, level)) {
                    if (breakLines(cps, widths, i, pt, textW).size() <= cap) best = pt;
                    else break;
                    if (level == 1 && pt >= breakPoints(cps, i, e, 0).get(0)) break; // 分句不越过本句
                }
                if (best > i) pageEnd = best;
            }
            if (pageEnd < 0) { // 硬断：本句前 cap 行
                int sentEnd = breakPoints(cps, i, e, 0).get(0);
                List<Line> lines = breakLines(cps, widths, i, sentEnd, textW);
                pageEnd = lines.size() <= cap ? sentEnd : lines.get(cap - 1).e;
                if (pageEnd <= i) pageEnd = Math.min(e, i + 1);
            }
            pages.add(new int[]{i, pageEnd});
            i = pageEnd;
        }
        if (pages.isEmpty()) pages.add(new int[]{s, e});
        // 末页孤行回拉
        if (pages.size() > 1 && cap >= 3) {
            int[] last = pages.get(pages.size() - 1);
            int[] prev = pages.get(pages.size() - 2);
            if (breakLines(cps, widths, last[0], last[1], textW).size() == 1) {
                int cut = -1;
                for (int pt : breakPoints(cps, prev[0], prev[1], 0)) {
                    if (pt > prev[0] && pt < prev[1]
                            && breakLines(cps, widths, pt, last[1], textW).size() <= cap
                            && breakLines(cps, widths, prev[0], pt, textW).size() >= 2) cut = pt;
                }
                if (cut < 0) {
                    List<Line> pl = breakLines(cps, widths, prev[0], prev[1], textW);
                    if (pl.size() >= 3) cut = pl.get(pl.size() - 1).s;
                }
                if (cut > prev[0] && cut < last[1]) { prev[1] = cut; last[0] = cut; }
            }
        }
        return pages;
    }

    // ---- 排版 ----

    public static Layout layout(Context ctx, int wDp, int hDp,
                                WidgetStore.Snapshot s, WidgetStore.Ref ref) {
        Layout L = new Layout();
        L.w = wDp; L.h = hDp; L.fs = fontScale(ctx);
        L.textX = SPINE + PAD_L;
        L.textW = Math.max(60f, wDp - L.textX - PAD_R);
        L.lineH = BODY_SP * BODY_LH * L.fs;
        L.bodyBottom = hDp - ACTIONS_H;
        WidgetStore.Entry e = ref.entry;

        float y = PAD_T + KICK_H;
        String head = "none".equals(nn(e.kind)) ? "" : nn(e.head).trim();
        String cont = nn(e.cont).trim();
        if (!cont.isEmpty()) {
            L.contTop = y + 10f;
            L.ruleTop = L.contTop + 17f * L.fs + 9f;
        } else if (!head.isEmpty()) {
            L.headCps = cpsOf(head);
            Paint hp = paint(serifBold(), 23f, L.fs, Color.BLACK);
            float track = 23f * 0.12f * L.fs;
            float[] hw = new float[L.headCps.length];
            for (int i = 0; i < hw.length; i++) {
                hw[i] = (e.headGaiji != null && e.headGaiji.containsKey(i)
                        ? 23f * L.fs : hp.measureText(str(L.headCps[i]))) + track;
            }
            List<Line> all = breakLines(L.headCps, hw, 0, L.headCps.length, L.textW + track);
            L.headTruncated = all.size() > 2;
            L.headLines = all.subList(0, Math.min(2, all.size()));
            if (L.headTruncated && L.headLines.size() == 2) {
                Line second = L.headLines.get(1);
                float ell = hp.measureText("…") + track;
                while (second.e > second.s + 1) {
                    float wsum = 0;
                    for (int i = second.s; i < second.e; i++) wsum += hw[i];
                    if (wsum + ell <= L.textW + track) break;
                    second.e--;
                }
            }
            L.headTop = y + 9f;
            L.ruleTop = L.headTop + L.headLines.size() * 23f * 1.22f * L.fs + 11f;
        } else {
            L.ruleTop = y + 11f; // 无小标题不编标题，只留卷类和短线
        }
        L.bodyTop = L.ruleTop + 4.5f + 13f;
        L.cap = Math.max(1, (int) Math.floor(
                (L.bodyBottom - BODY_BOTTOM_RESERVE - L.bodyTop) / L.lineH));

        L.cps = cpsOf(nn(e.text));
        Paint bp = paint(serif(), BODY_SP, L.fs, Color.BLACK);
        L.widths = new float[L.cps.length];
        for (int i = 0; i < L.cps.length; i++) {
            // 外字图占一字宽；注音不占字位（画在字上方）；ASCII 按真实量测自然半宽
            L.widths[i] = (e.gaiji != null && e.gaiji.containsKey(i))
                    ? BODY_SP * L.fs : bp.measureText(str(L.cps[i]));
        }
        int a = 0, b = L.cps.length;
        while (a < b && isBlank(L.cps[a])) a++;
        while (b > a && isBlank(L.cps[b - 1])) b--;
        for (int[] pg : paginate(L.cps, L.widths, a, Math.max(a, b), L.textW, L.cap)) {
            L.pageLines.add(breakLines(L.cps, L.widths, pg[0], pg[1], L.textW));
        }
        L.pages = Math.max(1, L.pageLines.size());
        return L;
    }

    private static boolean isBlank(int cp) {
        return cp == '\n' || cp == '\r' || cp == ' ' || cp == '\t' || cp == 0x3000;
    }

    // ---- 外字图 ----

    private static final Map<String, Bitmap> GAIJI_CACHE = new HashMap<>();

    private static Bitmap gaijiBitmap(WidgetStore.Book book, String ref) {
        if (ref == null || ref.isEmpty()) return null;
        String key = nn(book.id) + "|" + ref;
        synchronized (GAIJI_CACHE) {
            if (GAIJI_CACHE.containsKey(key)) return GAIJI_CACHE.get(key);
        }
        Bitmap bmp = null;
        try {
            String data = ref.startsWith("data:") ? ref
                    : (book.gaiji != null ? book.gaiji.optString(ref, "") : "");
            int comma = data.indexOf(',');
            if (comma > 0) {
                byte[] bytes = Base64.decode(data.substring(comma + 1), Base64.DEFAULT);
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
                o.inSampleSize = 1;
                while (o.outWidth / (o.inSampleSize * 2) >= 128
                        || o.outHeight / (o.inSampleSize * 2) >= 128) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false; // 外字只画一字大，原图再大也不整幅进内存
                bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, o);
            }
        } catch (Exception ignored) { bmp = null; }
        synchronized (GAIJI_CACHE) {
            if (GAIJI_CACHE.size() > 64) GAIJI_CACHE.clear();
            GAIJI_CACHE.put(key, bmp);
        }
        return bmp;
    }

    private static void drawGaiji(Canvas cv, Bitmap bmp, float x, float baseline,
                                  float em, boolean dark) {
        if (bmp == null || bmp.getWidth() <= 0 || bmp.getHeight() <= 0) return;
        float boxH = em * 0.92f; // 同工程 img.gaiji height:.92em
        float scale = Math.min(em / bmp.getWidth(), boxH / bmp.getHeight());
        float dw = bmp.getWidth() * scale, dh = bmp.getHeight() * scale;
        float left = x + (em - dw) / 2f, top = baseline - em * 0.08f - dh;
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        if (dark) {
            // 白底黑字反相后 screen，白底沉进墨纸（同工程 invert(1)+screen）
            ColorMatrix inv = new ColorMatrix(new float[]{
                    -1, 0, 0, 0, 255,  0, -1, 0, 0, 255,  0, 0, -1, 0, 255,  0, 0, 0, 1, 0});
            p.setColorFilter(new ColorMatrixColorFilter(inv));
            p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.SCREEN));
        } else {
            p.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.MULTIPLY));
        }
        cv.drawBitmap(bmp, null, new RectF(left, top, left + dw, top + dh), p);
    }

    // ---- 共通部件 ----

    private static Bitmap newPage(Context ctx, int wDp, int hDp, Theme t, Canvas[] out) {
        float d = ctx.getResources().getDisplayMetrics().density;
        Bitmap bmp = Bitmap.createBitmap(Math.max(1, Math.round(wDp * d)),
                Math.max(1, Math.round(hDp * d)), Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(bmp);
        cv.scale(d, d);
        Path clip = new Path();
        clip.addRoundRect(new RectF(0, 0, wDp, hDp), 20f, 20f, Path.Direction.CW);
        cv.clipPath(clip); // 圆角 20dp；桌面再裁一层也不冲突
        Paint bg = new Paint(); bg.setColor(t.paper);
        cv.drawRect(0, 0, wDp, hDp, bg);
        out[0] = cv;
        return bmp;
    }

    /** 书脊：场色整高、直排书名／作者、交界 4dp 撞色细线（自底向上＝全书已读比例）。无则次牌。 */
    private static void drawSpine(Canvas cv, Theme t, float fs, int hDp,
                                  String title, String author, float readRatio) {
        Paint fill = new Paint(); fill.setColor(t.f);
        cv.drawRect(0, 0, SPINE, hDp, fill);
        if (readRatio > 0f) {
            Paint prog = new Paint(); prog.setColor(t.c);
            float ph = Math.min(1f, readRatio) * hDp;
            cv.drawRect(SPINE - PROG_W, hDp - ph, SPINE, hDp, prog);
        }
        int[] tcps = clipCps(cpsOf(nn(title).trim()), 20); // 同 App 书脊 ellip(…,20)
        float sp = tcps.length > 12 ? 12f : tcps.length > 7 ? 13.5f : 16f;
        float trackEm = tcps.length > 12 ? 0.07f : tcps.length > 7 ? 0.14f : 0.28f;
        Paint tp = paint(serifBold(), sp, fs, Color.parseColor("#faf8f2"));
        tp.setTextAlign(Paint.Align.CENTER);
        float cx = (SPINE - PROG_W) / 2f;
        float y = 18f;
        float adv = sp * fs * (1f + trackEm);
        for (int cp : tcps) {
            if (y + sp * fs > hDp - 14f) break;
            cv.drawText(str(cp), cx, y + sp * fs * 0.86f, tp);
            y += adv;
        }
        int[] acps = clipCps(cpsOf(nn(author).trim()), 10);
        if (acps.length > 0) {
            Paint ap = paint(sans(), 10f, fs, Color.parseColor("#faf8f2"));
            ap.setAlpha(184); // .72
            ap.setTextAlign(Paint.Align.CENTER);
            y += 18f - sp * fs * trackEm;
            for (int cp : acps) {
                if (y + 10f * fs > hDp - 14f) break;
                cv.drawText(str(cp), cx, y + 10f * fs * 0.86f, ap);
                y += 10f * fs * 1.26f;
            }
        }
    }

    private static int[] clipCps(int[] cps, int max) {
        if (cps.length <= max) return cps;
        int[] out = new int[max];
        System.arraycopy(cps, 0, out, 0, max - 1);
        out[max - 1] = 0x2026;
        return out;
    }

    private static void drawRule(Canvas cv, Theme t, float x, float top) {
        Paint p = new Paint(); p.setColor(t.rule);
        cv.drawRect(x, top, x + 38f, top + 4.5f, p); // 场色短线
    }

    private static void drawFootLine(Canvas cv, Theme t, int wDp, int hDp) {
        Paint p = new Paint(); p.setColor(t.line);
        cv.drawRect(SPINE + PAD_L - 2f, hDp - ACTIONS_H, wDp - PAD_R + 2f,
                hDp - ACTIONS_H + 1f, p);
    }

    /** 真心形（设计稿 24 格路径）；已点墨心，不借书色。 */
    private static void drawHeart(Canvas cv, float cx, float cy, float size, int color, boolean on) {
        float k = size / 24f;
        Path p = new Path();
        p.moveTo(12, 20.5f);
        p.cubicTo(6, 16.5f, 3.5f, 13.2f, 3.5f, 9.6f);
        p.cubicTo(3.5f, 6.8f, 5.6f, 4.8f, 8.1f, 4.8f);
        p.cubicTo(9.7f, 4.8f, 11.1f, 5.6f, 12, 6.8f);
        p.cubicTo(12.9f, 5.6f, 14.3f, 4.8f, 15.9f, 4.8f);
        p.cubicTo(18.4f, 4.8f, 20.5f, 6.8f, 20.5f, 9.6f);
        p.cubicTo(20.5f, 13.2f, 18, 16.5f, 12, 20.5f);
        p.close();
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(color);
        paint.setStyle(on ? Paint.Style.FILL : Paint.Style.STROKE);
        paint.setStrokeWidth(1.6f * k);
        paint.setStrokeJoin(Paint.Join.ROUND);
        cv.save();
        cv.translate(cx - size / 2f, cy - size / 2f);
        cv.scale(k, k);
        cv.drawPath(p, paint);
        cv.restore();
    }

    /** 主动作：撞色小方块 + 粗字（+ 页数）+ 箭头 + 下线；续读下线撞色。返回无。 */
    private static void drawMainAction(Canvas cv, Theme t, float fs, int wDp, int hDp,
                                       String label, String frac, String arrow, boolean accentLine) {
        Paint lp = paint(sansBold(), 14.5f, fs, t.ink);
        Paint fp = paint(sans(), 11f, fs, t.muted);
        Paint ap = paint(sans(), 16f, fs, t.ink);
        float track = 14.5f * 0.16f * fs;
        float labelW = measureTracked(lp, label, track);
        float fracW = frac.isEmpty() ? 0 : 8f + fp.measureText(frac);
        float arrowW = ap.measureText(arrow);
        float right = wDp - PAD_R;
        float x = right - (9f + 8f + labelW + fracW + 8f + arrowW);
        float cy = hDp - ACTIONS_H / 2f;
        Paint sq = new Paint(); sq.setColor(t.c);
        cv.drawRect(x, cy - 4.5f, x + 9f, cy + 4.5f, sq);
        float labelX = x + 17f;
        drawTracked(cv, lp, label, labelX, cy + 14.5f * fs * 0.36f, track);
        float cx = labelX + labelW;
        if (!frac.isEmpty()) {
            cv.drawText(frac, cx + 8f, cy + 11f * fs * 0.36f, fp);
            cx += fracW;
        }
        cv.drawText(arrow, cx + 8f, cy + 16f * fs * 0.36f, ap);
        Paint under = new Paint(); under.setColor(accentLine ? t.c : t.ink);
        cv.drawRect(labelX, hDp - 9.5f, right, hDp - 7f, under);
    }

    private static void drawPrev(Canvas cv, Theme t, float fs, int hDp, String label) {
        Paint p = paint(sans(), 13f, fs, t.muted);
        float cy = hDp - ACTIONS_H / 2f;
        drawTracked(cv, p, "‹ " + label, SPINE + PAD_L + 4f,
                cy + 13f * fs * 0.36f, 13f * 0.14f * fs);
    }

    // ---- 一则 ----

    public static Bitmap renderEntry(Context ctx, WidgetStore.Snapshot s, WidgetStore.Ref ref,
                                     Layout L, int page, boolean hasPrev) {
        WidgetStore.Book book = ref.book;
        WidgetStore.Entry e = ref.entry;
        Theme t = theme(s.dark, book.color);
        Canvas[] holder = new Canvas[1];
        Bitmap bmp = newPage(ctx, L.w, L.h, t, holder);
        Canvas cv = holder[0];
        float fs = L.fs;

        int read = 0;
        if (book.entries != null) for (WidgetStore.Entry x : book.entries) if (x.read) read++;
        float ratio = (book.entries == null || book.entries.isEmpty())
                ? 0f : (float) read / book.entries.size();
        drawSpine(cv, t, fs, L.h, book.title, book.author, ratio);

        // 卷类行：section 以最后一个「 · 」分卷／类（卷十七　四灵部 + 撞色标签「鳞介」）
        String sec = nn(e.section).trim().isEmpty() ? "原文" : e.section.trim();
        int at = sec.lastIndexOf(" · ");
        String vol = at > 0 ? sec.substring(0, at).replace(" · ", "　") : "";
        String tab = at > 0 ? sec.substring(at + 3) : sec;
        Paint vp = paint(sansBold(), 10.5f, fs, t.ftext);
        Paint tp = paint(sansBold(), 10.5f, fs, t.oc);
        float vTrack = 10.5f * 0.20f * fs, tTrack = 10.5f * 0.22f * fs;
        String pg = L.pages > 1 ? "本则 " + (page + 1) + " / " + L.pages : "";
        Paint pp = paint(sans(), 10.5f, fs, t.muted);
        float pgW = pg.isEmpty() ? 0 : measureTracked(pp, pg, 10.5f * 0.12f * fs) + 10f;
        float avail = L.textW - pgW;
        tab = ellipsize(tp, tab, tTrack, Math.max(40f, avail * 0.66f) - 18f);
        float tabW = measureTracked(tp, tab, tTrack) + 18f;
        if (!vol.isEmpty()) vol = ellipsize(vp, vol, vTrack, avail - 10f - tabW);
        float kickBase = PAD_T + KICK_H * 0.74f;
        float x = L.textX;
        if (!vol.isEmpty()) {
            x += drawTracked(cv, vp, vol, x, kickBase, vTrack) + 10f;
        }
        Paint tabBg = new Paint(); tabBg.setColor(t.c);
        cv.drawRect(x, PAD_T + 0.5f, x + tabW, PAD_T + KICK_H, tabBg);
        drawTracked(cv, tp, tab, x + 10f, kickBase, tTrack);
        if (!pg.isEmpty()) {
            float w = measureTracked(pp, pg, 10.5f * 0.12f * fs);
            drawTracked(cv, pp, pg, L.textX + L.textW - w, kickBase, 10.5f * 0.12f * fs);
        }

        String cont = nn(e.cont).trim();
        if (!cont.isEmpty()) {
            Paint cp = paint(serif(), 12.5f, fs, t.sub);
            float track = 12.5f * 0.10f * fs;
            drawTracked(cv, cp, ellipsize(cp, cont, track, L.textW),
                    L.textX, L.contTop + 12.5f * fs * 0.92f, track);
        } else if (!L.headLines.isEmpty()) {
            Paint hp = paint(serifBold(), 23f, fs, t.ink);
            float track = 23f * 0.12f * fs;
            for (int li = 0; li < L.headLines.size(); li++) {
                Line line = L.headLines.get(li);
                float baseline = L.headTop + li * 23f * 1.22f * fs + 23f * fs * 0.94f;
                float cx = L.textX;
                for (int i = line.s; i < line.e; i++) {
                    String g = e.headGaiji != null ? e.headGaiji.get(i) : null;
                    if (g != null) {
                        drawGaiji(cv, gaijiBitmap(book, g), cx, baseline, 23f * fs, t.dark);
                        cx += 23f * fs + track;
                    } else {
                        String ch = str(L.headCps[i]);
                        cv.drawText(ch, cx, baseline, hp);
                        cx += hp.measureText(ch) + track;
                    }
                }
                if (L.headTruncated && li == L.headLines.size() - 1) {
                    cv.drawText("…", cx - track, baseline, hp);
                }
            }
        }
        drawRule(cv, t, L.textX, L.ruleTop);

        // 正文
        Paint bp = paint(serif(), BODY_SP, fs, t.body);
        Paint rp = paint(sans(), 9.5f, fs, t.faint);
        List<Line> lines = L.pageLines.get(Math.max(0, Math.min(page, L.pages - 1)));
        for (int li = 0; li < lines.size(); li++) {
            Line line = lines.get(li);
            float lineTop = L.bodyTop + li * L.lineH;
            float baseline = lineTop + L.lineH * 0.78f;
            int end = line.e;
            while (end > line.s && (L.cps[end - 1] == ' ' || L.cps[end - 1] == '\t')) end--;
            float natural = 0;
            for (int i = line.s; i < end; i++) natural += L.widths[i];
            int gaps = Math.max(0, end - line.s - 1);
            boolean justify = !line.paraEnd && li < lines.size() - 1 && gaps > 0
                    && natural >= L.textW * 0.80f;
            float spacing = justify ? (L.textW - natural) / gaps : 0f;
            float cx = L.textX;
            for (int i = line.s; i < end; i++) {
                String g = e.gaiji != null ? e.gaiji.get(i) : null;
                if (g != null) {
                    drawGaiji(cv, gaijiBitmap(book, g), cx, baseline, BODY_SP * fs, t.dark);
                } else if (L.cps[i] != ' ' && L.cps[i] != '\t') {
                    cv.drawText(str(L.cps[i]), cx, baseline, bp);
                }
                if (s.ruby && e.pinyin != null) {
                    String py = e.pinyin.get(i);
                    if (py != null && !py.isEmpty()) {
                        float pw = rp.measureText(py);
                        cv.drawText(py, cx + (L.widths[i] - pw) / 2f,
                                baseline - BODY_SP * fs - 2f, rp);
                    }
                }
                cx += L.widths[i] + spacing;
            }
        }

        // 长则右缘细轨（同 App 长则语言）
        if (L.pages > 1) {
            float railX = L.w - 7f, railTop = L.bodyTop + 2f, railBottom = L.bodyBottom - 8f;
            Paint track = new Paint(); track.setColor(t.line);
            cv.drawRect(railX, railTop, railX + 2f, railBottom, track);
            float seg = (railBottom - railTop) / L.pages;
            Paint thumb = new Paint(); thumb.setColor(t.c);
            cv.drawRect(railX, railTop + seg * page, railX + 2f, railTop + seg * (page + 1), thumb);
            // 末页「· 本则完 ·」（放得下才画；末页正好排满时不挤正文）
            if (page == L.pages - 1) {
                float y = L.bodyTop + lines.size() * L.lineH + 14f;
                if (y + 12f <= L.bodyBottom) {
                    Paint mp = paint(sans(), 10.5f, fs, t.muted);
                    drawTracked(cv, mp, "·　本则完　·", L.textX, y + 10.5f * fs * 0.9f,
                            10.5f * 0.30f * fs);
                }
            }
        }

        // 动作带（视觉字在位图，热区是真控件）
        drawFootLine(cv, t, L.w, L.h);
        if (hasPrev) drawPrev(cv, t, fs, L.h, page > 0 ? "上一页" : "上一则");
        float heartCx = SPINE + 0.39f * (L.w - SPINE); // 与 layout 热区权重 30/18/52 对齐
        drawHeart(cv, heartCx, L.h - ACTIONS_H / 2f, 21f,
                e.liked ? t.ink : t.ctrl, e.liked);
        if (page < L.pages - 1) {
            drawMainAction(cv, t, fs, L.w, L.h, "续读", (page + 1) + "/" + L.pages, "↓", true);
        } else {
            drawMainAction(cv, t, fs, L.w, L.h, "下一则", "", "›", false);
        }
        return bmp;
    }

    // ---- 空状态／无镜像／书末（同一骨架）----

    private static Bitmap renderMessage(Context ctx, int wDp, int hDp, Theme t,
                                        String spineTitle, String spineAuthor, float ratio,
                                        String kick, String big1, String big2, String body,
                                        String prevLabel, String mainLabel, boolean mainLeft) {
        Canvas[] holder = new Canvas[1];
        Bitmap bmp = newPage(ctx, wDp, hDp, t, holder);
        Canvas cv = holder[0];
        float fs = fontScale(ctx);
        drawSpine(cv, t, fs, hDp, spineTitle, spineAuthor, ratio);
        float textX = SPINE + PAD_L;
        Paint vp = paint(sansBold(), 10.5f, fs, t.ftext);
        drawTracked(cv, vp, kick, textX, PAD_T + KICK_H * 0.74f, 10.5f * 0.20f * fs);
        drawRule(cv, t, textX, PAD_T + KICK_H + 11f);

        float areaTop = PAD_T + KICK_H + 11f + 4.5f, areaBottom = hDp - ACTIONS_H;
        Paint big = paint(serifBold(), 21f, fs, t.ink);
        Paint bp = paint(sans(), 12.5f, fs, t.muted);
        String[] bodyLines = body.split("\n");
        float bigH = 2 * 21f * 1.5f * fs;
        float bodyH = bodyLines.length * 12.5f * 1.8f * fs;
        float y = areaTop + Math.max(0f, (areaBottom - 18f - areaTop - bigH - 10f - bodyH) / 2f);
        drawTracked(cv, big, big1, textX, y + 21f * fs * 1.12f, 21f * 0.10f * fs);
        drawTracked(cv, big, big2, textX, y + 21f * 1.5f * fs + 21f * fs * 1.12f, 21f * 0.10f * fs);
        float by = y + bigH + 10f;
        for (String line : bodyLines) {
            drawTracked(cv, bp, line, textX, by + 12.5f * fs * 1.15f, 12.5f * 0.04f * fs);
            by += 12.5f * 1.8f * fs;
        }

        drawFootLine(cv, t, wDp, hDp);
        if (prevLabel != null) drawPrev(cv, t, fs, hDp, prevLabel);
        if (mainLeft) {
            // 空状态「打开夜航导入」靠左（设计稿 openbtn），无下线
            float cy = hDp - ACTIONS_H / 2f;
            Paint sq = new Paint(); sq.setColor(t.c);
            cv.drawRect(textX, cy - 4.5f, textX + 9f, cy + 4.5f, sq);
            Paint lp = paint(sansBold(), 14f, fs, t.ink);
            float track = 14f * 0.16f * fs;
            float w = drawTracked(cv, lp, mainLabel, textX + 17f, cy + 14f * fs * 0.36f, track);
            Paint ap = paint(sans(), 16f, fs, t.ink);
            cv.drawText("›", textX + 17f + w + 10f, cy + 16f * fs * 0.36f, ap);
        } else {
            drawMainAction(cv, t, fs, wDp, hDp, mainLabel, "", "›", false);
        }
        return bmp;
    }

    /** 还没导入／当前书已删：蓝书脊「夜航」，不留白卡片、不报错。 */
    public static Bitmap renderEmpty(Context ctx, int wDp, int hDp, boolean dark) {
        return renderMessage(ctx, wDp, hDp, theme(dark, 0), "夜航", "", 0f, "夜航",
                "桌面上", "还没有书",
                "导入一本书之后，你正在读的那一则\n就会留在这里。",
                null, "打开夜航导入", true);
    }

    /** 原生镜像还没有：不假装没书，明说先打开一次夜航。 */
    public static Bitmap renderNoMirror(Context ctx, int wDp, int hDp, boolean dark) {
        return renderMessage(ctx, wDp, hDp, theme(dark, 0), "夜航", "", 0f, "夜航",
                "打开一次", "夜航",
                "小部件要先等夜航把正在读的那一则\n留一份在桌面这边。",
                null, "打开夜航", true);
    }

    /**
     * 走到头：书脊还是这本书，左键回这一则。文案按模式同 App renderEndPanel 口径——
     * 顺序有未读只是「到书末了」、温故「温故到此」、随机/混读看当前则读没读，
     * 不许一律写「这本书读完了」。
     */
    public static Bitmap renderBookEnd(Context ctx, int wDp, int hDp,
                                       WidgetStore.Snapshot s, WidgetStore.Ref ref) {
        WidgetStore.Book book = ref.book;
        int read = 0, allLiked = 0;
        if (book.entries != null) for (WidgetStore.Entry x : book.entries) if (x.read) read++;
        for (WidgetStore.Book b : s.books) for (WidgetStore.Entry x : b.entries) if (x.liked) allLiked++;
        int all = book.entries == null ? 0 : book.entries.size();
        float ratio = all == 0 ? 0f : (float) read / all;
        String kick, big1, big2, body, main;
        if ("review".equals(s.mode)) {
            kick = "温故"; big1 = "温故"; big2 = "到此";
            body = "喜欢的 " + allLiked + " 则都留在这里，\n随时可以再来。";
            main = "打开夜航";
        } else if ("random".equals(s.mode) || "mixed".equals(s.mode)) {
            kick = "mixed".equals(s.mode) ? "混读" : "随机";
            if (!ref.entry.read) {
                big1 = "抽到"; big2 = "这里了";
                body = "除当前这一则外，\n没有未读的则可抽了。";
            } else {
                big1 = "未读的"; big2 = "已经抽完";
                body = "这一轮没有未读的则了。\n想重读可以切到顺序，或换一本。";
            }
            main = "打开夜航";
        } else if (all - read > 0) {
            kick = "书末"; big1 = "这本书"; big2 = "到书末了";
            body = "共 " + all + " 则，已读 " + read + " 则，\n还有 " + (all - read)
                    + " 则未读。\n刷到书末不等于读过。";
            main = "打开夜航";
        } else {
            kick = "书末"; big1 = "这本书"; big2 = "读完了";
            body = all + " 则，全部读过。\n打开夜航，选下一本。";
            main = "打开夜航选一本";
        }
        return renderMessage(ctx, wDp, hDp, theme(s.dark, book.color),
                book.title, book.author, ratio, kick, big1, big2, body,
                "回这一则", main, false);
    }
}
