package com.yehang.reader;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.widget.RemoteViews;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 夜航桌面小部件 Provider。
 *
 * 无定时刷新（updatePeriodMillis=0）：只在系统 onUpdate（开机／更新／添加）、尺寸变化、
 * 点按动作、以及 App 写完镜像后调用 refreshAll 时重画。深色跟随镜像里的 App 深色
 * （Snapshot.dark）；系统深色切换而镜像没变时不强改——下次 App 写镜像或点按时自然跟上。
 * 无镜像时无从知道 App 深色，那一页才看系统深色。
 *
 * 多实例：当前则共享（镜像一份），页状态按实例（WidgetEngine.getPage/setPage），
 * 书末态也按实例存在本路自有的 SharedPreferences（yehang_widget_ui）里：
 * end_<widgetId> = 走到书末时那一则的 id。当前则一旦不是它（App 里换了书／换了则），
 * 书末态自动作废；书末点「上一则」回末则最后一页，不跳过末则。
 */
public class YehangWidgetProvider extends AppWidgetProvider {

    static final String ACTION_PREV = "com.yehang.reader.widget.PREV";
    static final String ACTION_LIKE = "com.yehang.reader.widget.LIKE";
    static final String ACTION_NEXT = "com.yehang.reader.widget.NEXT";
    private static final String UI_PREFS = "yehang_widget_ui";
    /** 广播不占主线程：镜像可数 MB，载入+排版+画图全在单线程串行（点按也不乱序）。 */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor();
    /** 与镜像落盘线程的 refreshAll 互斥，旧快照不许盖新动作（synchronized 可重入）。 */
    private static final Object UPDATE_LOCK = new Object();

    /** App 每次写完镜像（saveMirror）后调用；镜像只载一次，逐实例按实际尺寸重画。 */
    public static void refreshAll(Context c) {
        int[] ids = AppWidgetManager.getInstance(c)
                .getAppWidgetIds(new ComponentName(c, YehangWidgetProvider.class));
        if (ids == null || ids.length == 0) return; // 没小部件不白载数 MB 镜像
        synchronized (UPDATE_LOCK) { refreshAll(c, WidgetStore.load(c)); }
    }

    /** 已有快照就不重载数 MB 镜像；动作已就地改快照，与重载等价。须持 UPDATE_LOCK。 */
    private static void refreshAll(Context c, WidgetStore.Snapshot s) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(c);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(c, YehangWidgetProvider.class));
        if (ids == null) return;
        for (int id : ids) updateOne(c, mgr, id, s);
    }

    @Override
    public void onUpdate(Context c, AppWidgetManager mgr, int[] ids) {
        synchronized (UPDATE_LOCK) {
            WidgetStore.Snapshot s = WidgetStore.load(c);
            for (int id : ids) updateOne(c, mgr, id, s);
        }
    }

    @Override
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager mgr, int id, Bundle options) {
        synchronized (UPDATE_LOCK) { updateOne(c, mgr, id, WidgetStore.load(c)); } // 尺寸变化重排，页码 clamp
    }

    @Override
    public void onDeleted(Context c, int[] ids) {
        SharedPreferences.Editor ed = c.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit();
        for (int id : ids) {
            ed.remove("end_" + id);
            WidgetEngine.clearPage(c, id);
        }
        ed.apply();
    }

    @Override
    public void onReceive(final Context c, final Intent intent) {
        // goAsync 后仍有广播时限（约 10 秒），但数 MB 载入+画图不再卡主线程/ANR；
        // 单线程串行，连点按到达序处理。任何异常都 finish，不拖死广播队列。
        final PendingResult pending = goAsync();
        final Context app = c.getApplicationContext();
        IO.execute(() -> {
            try {
                String a = intent.getAction();
                if (ACTION_PREV.equals(a) || ACTION_LIKE.equals(a) || ACTION_NEXT.equals(a)) {
                    int id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,
                            AppWidgetManager.INVALID_APPWIDGET_ID);
                    if (id != AppWidgetManager.INVALID_APPWIDGET_ID) {
                        synchronized (UPDATE_LOCK) { handle(app, id, a); }
                    }
                } else {
                    YehangWidgetProvider.super.onReceive(app, intent);
                }
            } catch (Exception ignored) {
                // 渲染/系统异常只丢这一次更新，下次点按或镜像刷新自然重画
            } finally {
                pending.finish();
            }
        });
    }

    // ---- 动作 ----

    private static void handle(Context c, int id, String action) {
        WidgetStore.Snapshot s = WidgetStore.load(c);
        if (s == null) { refreshAll(c, null); return; }
        WidgetStore.Ref ref = WidgetEngine.current(s);
        if (ref == null || ref.entry == null) { refreshAll(c, s); return; }
        int[] size = sizeDp(c, AppWidgetManager.getInstance(c), id);
        WidgetRenderer.Layout layout = WidgetRenderer.layout(c, size[0], size[1], s, ref);
        int page = clampPage(WidgetEngine.getPage(c, id, ref.entry.id), layout.pages);

        if (isBookEnd(c, id, ref)) {
            if (ACTION_PREV.equals(action)) {
                clearBookEnd(c, id);
                WidgetEngine.setPage(c, id, ref.entry.id, layout.pages - 1);
            }
            refreshAll(c, s);
            return;
        }
        if (ACTION_LIKE.equals(action)) {
            WidgetEngine.toggleLike(c, s, ref);
        } else if (ACTION_NEXT.equals(action)) {
            if (page < layout.pages - 1) {
                WidgetEngine.setPage(c, id, ref.entry.id, page + 1);
            } else {
                // 续读走完最后一页再点下一则才可能记已读（口径在 shouldMarkRead）
                boolean moved = WidgetEngine.goNext(c, s, ref,
                        WidgetEngine.shouldMarkRead(c, s, ref.entry, true));
                if (moved) {
                    clearBookEnd(c, id);
                    WidgetEngine.clearPage(c, id);
                } else if (WidgetEngine.nextRef(s, ref) == null) {
                    setBookEnd(c, id, ref.entry.id); // 真无下一则才进书末；补丁没写成只重画
                }
            }
        } else { // PREV
            if (page > 0) {
                WidgetEngine.setPage(c, id, ref.entry.id, page - 1);
            } else if (WidgetEngine.goPrev(c, s, ref)) {
                clearBookEnd(c, id);
                // 同 App 上一则落则尾：长则停最后一页，往回翻是连着的
                WidgetStore.Ref now = WidgetEngine.current(s);
                if (now != null && now.entry != null) {
                    WidgetRenderer.Layout nl = WidgetRenderer.layout(c, size[0], size[1], s, now);
                    WidgetEngine.setPage(c, id, now.entry.id, nl.pages - 1);
                } else {
                    WidgetEngine.clearPage(c, id);
                }
            }
        }
        refreshAll(c, s); // 当前则／喜欢是共享的，所有实例一起跟上；页动作也顺带对齐
    }

    // ---- 书末态（本路自有存储，不碰镜像与事件队列）----

    private static boolean isBookEnd(Context c, int id, WidgetStore.Ref ref) {
        String end = c.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
                .getString("end_" + id, null);
        if (end == null) return false;
        if (end.equals(ref.entry.id)) return true;
        clearBookEnd(c, id); // 当前则已变，书末态作废
        return false;
    }
    private static void setBookEnd(Context c, int id, String entryId) {
        c.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .putString("end_" + id, entryId).apply();
    }
    private static void clearBookEnd(Context c, int id) {
        c.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
                .remove("end_" + id).apply();
    }

    // ---- 渲染一个实例 ----

    private static int clampPage(int page, int pages) {
        return Math.max(0, Math.min(page, Math.max(0, pages - 1)));
    }

    /** 实际尺寸：竖屏取 MIN_WIDTH×MAX_HEIGHT，横屏反之（官方口径）；拿不到才用设计基准。 */
    private static int[] sizeDp(Context c, AppWidgetManager mgr, int id) {
        Bundle o = mgr.getAppWidgetOptions(id);
        boolean landscape = c.getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int w = o.getInt(landscape ? AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                                   : AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0);
        int h = o.getInt(landscape ? AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                                   : AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0);
        if (w <= 0) w = 344;
        if (h <= 0) h = 314;
        // 只防畸形尺寸，不把真实小尺寸钳大再 fitXY 压扁
        return new int[]{Math.max(180, Math.min(800, w)), Math.max(160, Math.min(900, h))};
    }

    private static void updateOne(Context c, AppWidgetManager mgr, int id, WidgetStore.Snapshot s) {
        int[] size = sizeDp(c, mgr, id);
        RemoteViews rv = new RemoteViews(c.getPackageName(), R.layout.yehang_widget);
        WidgetStore.Ref ref = s == null ? null : WidgetEngine.current(s);

        if (s == null || ref == null || ref.entry == null || ref.book == null) {
            boolean dark = s != null ? s.dark
                    : (c.getResources().getConfiguration().uiMode
                            & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
            rv.setImageViewBitmap(R.id.widget_page, s == null
                    ? WidgetRenderer.renderNoMirror(c, size[0], size[1], dark)
                    : WidgetRenderer.renderEmpty(c, size[0], size[1], dark));
            PendingIntent open = openIntent(c, id, null);
            bind(rv, R.id.widget_body, open, "打开夜航");
            bind(rv, R.id.widget_prev, open, "打开夜航");
            bind(rv, R.id.widget_like, open, "打开夜航");
            bind(rv, R.id.widget_next, open, s == null ? "打开夜航" : "打开夜航导入");
            mgr.updateAppWidget(id, rv);
            return;
        }

        if (isBookEnd(c, id, ref)) {
            rv.setImageViewBitmap(R.id.widget_page,
                    WidgetRenderer.renderBookEnd(c, size[0], size[1], s, ref));
            PendingIntent open = openIntent(c, id, ref.entry.id);
            bind(rv, R.id.widget_body, open, "打开夜航");
            bind(rv, R.id.widget_prev, actionIntent(c, id, ACTION_PREV, 1), "回这一则");
            bind(rv, R.id.widget_like, open, "打开夜航");
            bind(rv, R.id.widget_next, open, "打开夜航");
            mgr.updateAppWidget(id, rv);
            return;
        }

        WidgetRenderer.Layout layout = WidgetRenderer.layout(c, size[0], size[1], s, ref);
        int stored = WidgetEngine.getPage(c, id, ref.entry.id);
        int page = clampPage(stored, layout.pages);
        // 恒钉当前条目（同值时 setPage 不写盘）：否则别的实例换则后旧页状态残留，
        // 日后回到旧则会复活旧页码，而不是从第一页/则尾开始
        WidgetEngine.setPage(c, id, ref.entry.id, page);
        boolean hasPrev = page > 0 || WidgetEngine.prevRef(s, ref) != null;
        rv.setImageViewBitmap(R.id.widget_page,
                WidgetRenderer.renderEntry(c, s, ref, layout, page, hasPrev));
        WidgetEngine.noteShown(c, ref.entry.id);

        bind(rv, R.id.widget_body, openIntent(c, id, ref.entry.id), bodyDescription(ref, page, layout.pages));
        bind(rv, R.id.widget_prev, actionIntent(c, id, ACTION_PREV, 1),
                page > 0 ? "上一页" : "上一则");
        bind(rv, R.id.widget_like, actionIntent(c, id, ACTION_LIKE, 2),
                ref.entry.liked ? "取消喜欢" : "喜欢");
        bind(rv, R.id.widget_next, actionIntent(c, id, ACTION_NEXT, 3),
                page < layout.pages - 1
                        ? "续读，第 " + (page + 1) + " 页，共 " + layout.pages + " 页"
                        : "下一则");
        mgr.updateAppWidget(id, rv);
    }

    /** 正文在位图里，读屏靠这里：书名/条头/正文起首，不只报一个按钮名。 */
    private static String bodyDescription(WidgetStore.Ref ref, int page, int pages) {
        String text = ref.entry.text == null ? "" : ref.entry.text;
        int n = text.codePointCount(0, text.length());
        if (n > 160) text = text.substring(0, text.offsetByCodePoints(0, 160)) + "…";
        String head = ref.entry.head == null || ref.entry.head.isEmpty() ? "" : ref.entry.head + "。";
        return "《" + ref.book.title + "》" + head + text
                + (pages > 1 ? "（第 " + (page + 1) + " 页，共 " + pages + " 页）" : "")
                + "。点按在夜航里读这一则";
    }

    private static void bind(RemoteViews rv, int viewId, PendingIntent pi, String description) {
        rv.setOnClickPendingIntent(viewId, pi);
        rv.setContentDescription(viewId, description);
    }

    private static PendingIntent actionIntent(Context c, int id, String action, int code) {
        Intent i = new Intent(c, YehangWidgetProvider.class);
        i.setAction(action);
        i.setData(Uri.parse("yehang-widget://" + id + "/" + code)); // 实例×动作唯一，extras 不算身份
        i.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id);
        return PendingIntent.getBroadcast(c, id * 10 + code, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** 点正文进 App 这一则：MainActivity singleTop + CLEAR_TOP，已在前台也走 onNewIntent。 */
    private static PendingIntent openIntent(Context c, int id, String entryId) {
        Intent i = new Intent(c, MainActivity.class);
        i.setAction(Intent.ACTION_VIEW);
        i.setData(Uri.parse("yehang-widget://" + id + "/open"));
        i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (entryId != null) i.putExtra("yehang_entry_id", entryId);
        return PendingIntent.getActivity(c, id * 10 + 9, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
