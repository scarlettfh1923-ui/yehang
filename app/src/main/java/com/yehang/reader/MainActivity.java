package com.yehang.reader;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import androidx.core.content.FileProvider;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * 夜航 v0.4.0 原生薄壳。
 *
 * WebView 是一块固定全屏画布：系统栏 / 挖孔 / 输入法 insets 一律不参与
 * 原生排版（不加 padding、不改尺寸），版心与安全区由 Web 层自己决定。
 * 因此系统栏显隐只改变栏本身的可见性，画布大小与位置始终不变，正文不移位。
 */
public class MainActivity extends Activity {
    /** 分享图上限：1080x1440 Canvas PNG 约数百 KB，4 MB 是防失控的安全阀。 */
    private static final int MAX_SHARE_PNG_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SHARE_PNG_BASE64_CHARS = ((MAX_SHARE_PNG_BYTES + 2) / 3) * 4;
    /** Intent / 剪贴板都走 Binder（事务上限约 1 MB），文字在此先明说拒绝。 */
    private static final int MAX_SHARE_TEXT_CHARS = 200_000;
    private static final byte[] PNG_MAGIC = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};

    private WebView web;
    private ValueCallback<Uri[]> picker;
    private String backup;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    /**
     * 小部件镜像专用单线程：不与 DeepSeek 请求共用 io，免得一次最长 120 秒的
     * API 调用把镜像落盘堵在后面。销毁时 shutdown（不是 shutdownNow），
     * 已排队的镜像写完再停。
     */
    private final ExecutorService widgetIo = Executors.newSingleThreadExecutor();
    /** 小部件深链 extra：条目 id。manifest 须 singleTop，热启动才走 onNewIntent。 */
    private static final String EXTRA_ENTRY_ID = "yehang_entry_id";
    /** 镜像上限只是防失控的安全阀：数本大书 + 外字图也远在其内。 */
    private static final int MAX_WIDGET_MIRROR_CHARS = 64 * 1024 * 1024;
    private boolean pageLoaded = false;
    private String pendingEntryId = null;

    /** Web 层最近一次要求的系统栏状态；回前台时按它重申（旧系统沉浸标志易丢）。 */
    private boolean systemBarsVisible = true;
    /**
     * Web 层当前是否深色底（true = 深色背景，系统栏图标须为浅色）。默认 false，
     * 与主题首帧 light 初值一致；Web 在冷启动恢复与切换深浅时经
     * setSystemBarsDark 告知。只在 UI 线程读写，显隐 / 回前台重申时一并带上，
     * 明暗不会被沉浸显隐冲掉。Activity 重建时 Web 重新加载并按约定再调一次，
     * 故不进 Bundle。
     */
    private boolean systemBarsDark = false;
    /** 一次返回的 JS 判断在途时不再叠发，避免连按 / 连滑把层级多退一层。 */
    private boolean backInFlight = false;
    /**
     * API 33+ 的 OnBackInvokedCallback。以 Object 持有，避免在 minSdk 26 的
     * 设备上字段类型直接引用 API 33 才有的类；只在版本守卫内还原类型。
     */
    private Object backCallback;

    @Override
    public void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        web.setFitsSystemWindows(false);
        web.setPadding(0, 0, 0, 0);
        setContentView(web, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        // 必须在 setContentView 之后：DecorView 未就位时 getInsetsController() 可为 null。
        configureWindow();
        applySystemBars();
        registerBackCallback();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        web.addJavascriptInterface(new Bridge(), "AndroidBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                // origin 与 v0.2 逐字相同：localStorage 按 origin 隔离，改了旧数据就看不见。
                if ("https://appassets.androidplatform.net/index.html".equals(r.getUrl().toString())) {
                    try {
                        return new WebResourceResponse("text/html", "UTF-8", getAssets().open("index.html"));
                    } catch (IOException ignored) {
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 403, "Forbidden",
                        Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }

            @Override
            public void onPageFinished(WebView v, String url) {
                super.onPageFinished(v, url);
                pageLoaded = true;
                // 冷启动深链：JS 已在启动时对账+首渲，这里再落到点名的那一则
                if (pendingEntryId != null) {
                    String id = pendingEntryId;
                    pendingEntryId = null;
                    openEntry(id);
                }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (picker != null) picker.onReceiveValue(null);
                picker = cb;
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    startActivityForResult(i, 10);
                    return true;
                } catch (Exception e) {
                    picker = null;
                    cb.onReceiveValue(null);
                    return false;
                }
            }
        });
        pendingEntryId = takeEntryId(getIntent());
        web.loadUrl("https://appassets.androidplatform.net/index.html");
    }

    // ---------------------------------------------------------------- 小部件深链 / 回前台对账

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String id = takeEntryId(intent);
        if (id == null) return;
        if (pageLoaded) openEntry(id);
        else pendingEntryId = id;
    }

    /** 取走即删 extra：Activity 重建时同一 Intent 不把用户再拽回那一则。 */
    private static String takeEntryId(Intent intent) {
        if (intent == null) return null;
        String id = intent.getStringExtra(EXTRA_ENTRY_ID);
        intent.removeExtra(EXTRA_ENTRY_ID);
        return id == null || id.isEmpty() ? null : id;
    }

    /** id 经 JSONObject.quote 安全转义；JS 侧先对账，条目不存在静默。只在 UI 线程调。 */
    private void openEntry(String id) {
        if (web == null || id == null) return;
        web.evaluateJavascript(
                "window.YehangOpenEntry&&YehangOpenEntry(" + JSONObject.quote(id) + ")", null);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 回前台先对账再渲染（JS 内防重入、无 pending 便宜返回）。
        // 冷启动首轮页面未加载完时跳过：JS 启动路径自己会对账。
        if (web != null && pageLoaded) {
            web.evaluateJavascript(
                    "window.YehangWidgetReconcile&&YehangWidgetReconcile()", null);
        }
    }

    @Override
    protected void onPause() {
        // 防抖/分块中的小部件镜像同步发完再退后台（无待发时 JS 便宜返回）；
        // evaluateJavascript 本身异步排队，这是尽力而为，不是进程被杀前的保证。
        if (web != null && pageLoaded) {
            web.evaluateJavascript("window.YehangWidgetFlush&&YehangWidgetFlush()", null);
        }
        super.onPause();
    }

    // ---------------------------------------------------------------- 系统栏

    /** 一次性窗口配置：内容延伸到系统栏与挖孔之下，栏透明、无对比度遮罩。 */
    private void configureWindow() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        }
        // 旧系统靠 applySystemBars() 里的 LAYOUT_* 标志达到同一效果；
        // 两条路都要求栏背景由窗口画、且为透明，而不是半透明系统遮罩。
        w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        // targetSdk 35 上这两句是平台声明的 no-op（栏本就强制透明），留给旧系统用。
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams a = w.getAttributes();
            a.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            w.setAttributes(a);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
    }

    /**
     * 系统栏唯一出口：按 {@link #systemBarsVisible} 显隐、按
     * {@link #systemBarsDark} 定图标明暗，每次两样一起重申，互不冲掉。
     * 只许在 UI 线程调用。平台的 LIGHT_* 指「浅色栏底、深色图标」，
     * 故 Web 深色底（dark = true）时恰恰要清掉这两位，图标才变浅。
     * 栏底始终透明（见 configureWindow），这里不碰颜色 / insets / 画布。
     */
    private void applySystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            // 控制器未就位就先留着已保存的状态，onWindowFocusChanged 会再重申。
            if (c == null) return;
            int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            // mask 只圈这两位，其余 appearance 位（如 caption）不动。
            c.setSystemBarsAppearance(systemBarsDark ? 0 : lightBars, lightBars);
            // 藏起时从边缘滑入只短暂浮现，不把栏永久唤回、也不改画布。
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if (systemBarsVisible) {
                c.show(WindowInsets.Type.systemBars());
            } else {
                c.hide(WindowInsets.Type.systemBars());
            }
        } else {
            // API 26-29：LAYOUT_* 三件套显隐两态都带，画布才不会随栏显隐改尺寸。
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!systemBarsDark) {
                // LIGHT_STATUS_BAR = API 23，LIGHT_NAVIGATION_BAR = API 26
                // （官方 API 26 diff 新增，正好 = minSdk；API 27 才有的是主题
                // 属性 windowLightNavigationBar，不是这个 View 标志），故 26-29
                // 整段可直接用，不再分 27。深色时两位都不带 = 浅色图标。
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                        | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            if (!systemBarsVisible) {
                flags |= View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            }
            // 整组覆写而非读改写：明暗 / 显隐都以本类保存的状态为准，
            // 主题首帧 light 初值与厂商残留标志不会漏进来。
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        // 选文件 / 保存窗 / 切后台回来后重申 Web 层要的状态，不让栏自己复活。
        if (hasFocus) applySystemBars();
    }

    // ---------------------------------------------------------------- 返回

    /**
     * 无 AndroidX 依赖的返回接管，两路共用 {@link #handleBack()}：
     * API 33+ 注册框架 OnBackInvokedCallback（manifest 已开
     * enableOnBackInvokedCallback，按钮与边缘手势返回都走它）；
     * API 26-32 走 onBackPressed()（该段系统手势返回本就派发到它）。
     */
    private void registerBackCallback() {
        if (Build.VERSION.SDK_INT < 33) return;
        OnBackInvokedCallback cb = this::handleBack;
        backCallback = cb;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb);
    }

    private void unregisterBackCallback() {
        if (Build.VERSION.SDK_INT < 33 || backCallback == null) return;
        getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(
                (OnBackInvokedCallback) backCallback);
        backCallback = null;
    }

    @Override
    public void onBackPressed() {
        // API 33+ 已由 OnBackInvokedCallback 接管，系统不再派发到这里；
        // 即使个别厂商仍派发，也进同一入口，不会两套逻辑打架。
        handleBack();
    }

    /**
     * 问 Web 层这一次返回归谁：window.YehangBack() 返回 true 表示它已消费
     * （只退最上层），false / 未定义 / 抛错（回调值为 "null"）一律退出。
     * evaluateJavascript 的回调值是 JSON 文本，故与字符串 "true" 比较。
     */
    private void handleBack() {
        if (backInFlight) return;
        if (web == null) {
            finish();
            return;
        }
        backInFlight = true;
        web.evaluateJavascript("window.YehangBack?YehangBack():false", value -> {
            backInFlight = false;
            if (!"true".equals(value)) finish();
        });
    }

    // ---------------------------------------------------------------- Bridge

    private void reply(String id, boolean ok, String result) {
        runOnUiThread(() -> {
            if (web != null) {
                web.evaluateJavascript("window.nativeResult(" + JSONObject.quote(id) + "," + ok + ","
                        + JSONObject.quote(result) + ")", null);
            }
        });
    }

    private class Bridge {
        @JavascriptInterface
        public void request(String id, String key, String payload) {
            io.submit(() -> HttpsURLConnectionSafe(id, key, payload));
        }

        /** JS 接口线程不是 UI 线程，窗口操作必须投回 UI 线程。 */
        @JavascriptInterface
        public void setSystemBarsVisible(boolean visible) {
            runOnUiThread(() -> {
                systemBarsVisible = visible;
                applySystemBars();
            });
        }

        /**
         * Web 深浅同步（v0.4.0 约定接口）：dark = true 表示 Web 当前深色底，
         * 系统栏图标切浅色；false 切回深色图标。Web 在冷启动恢复与每次切换
         * 时调用。状态存进 systemBarsDark 并走同一 applySystemBars，
         * 栏正藏着时也照存照设，之后显形 / 边缘滑入浮现 / 回前台都仍正确。
         */
        @JavascriptInterface
        public void setSystemBarsDark(boolean dark) {
            runOnUiThread(() -> {
                systemBarsDark = dark;
                applySystemBars();
            });
        }

        /**
         * 分享三方法（v0.4.0 定死接口）：返回 "ok" 或 "error:" + 简短中文原因，
         * 绝不把异常抛到 JS。校验 / 解码 / 写文件在本（JS 接口）线程同步做完，
         * 只有发 Intent / 写剪贴板投 UI 线程并等它真实结果回来，不假报 ok。
         */
        @JavascriptInterface
        public String shareImage(String base64Png, String fileName, String title) {
            return shareImageInternal(base64Png, fileName, title);
        }

        @JavascriptInterface
        public String shareText(String text, String title) {
            return shareTextInternal(text, title);
        }

        @JavascriptInterface
        public String copyText(String text) {
            return copyTextInternal(text);
        }

        /**
         * 小部件三方法（定版接口）。镜像数 MB，投专用线程落盘+刷新小部件；
         * 待对账队列小，同步直读返回；ack 同步写完，JS 才知道队列真清了。
         * 三者都不把异常抛到 JS：同步失败只丢这一份镜像，阅读不受影响。
         */
        @JavascriptInterface
        public void syncWidgetMirror(String json) {
            if (json == null || json.isEmpty() || json.length() > MAX_WIDGET_MIRROR_CHARS) return;
            try {
                widgetIo.submit(() -> WidgetStore.saveMirror(getApplicationContext(), json));
            } catch (Exception ignored) {
                // Activity 销毁中线程已停：下次启动 JS 会主动再发一份
            }
        }

        @JavascriptInterface
        public String widgetPendingEvents() {
            try {
                return WidgetStore.pendingJson(getApplicationContext());
            } catch (Exception e) {
                return "{\"ackSeq\":0,\"pending\":[]}";
            }
        }

        @JavascriptInterface
        public void widgetAckEvents(long seq) {
            try {
                WidgetStore.ack(getApplicationContext(), seq);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public void saveBackup(String data) {
            runOnUiThread(() -> {
                backup = data;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/json");
                i.putExtra(Intent.EXTRA_TITLE, "yehang-backup.json");
                try {
                    startActivityForResult(i, 11);
                } catch (Exception e) {
                    backup = null;
                    Toast.makeText(MainActivity.this, "不能打开保存窗口", Toast.LENGTH_SHORT).show();
                }
            });
        }
    }

    // ---------------------------------------------------------------- 分享

    /**
     * Canvas PNG（裸 Base64，或 data:image/png;base64, 前缀，两者都认；其余
     * data: 前缀明说拒绝）-> cacheDir/share/ 临时文件 -> FileProvider
     * content:// -> ACTION_SEND image/png + 系统面板。只给临时读授权，
     * 不加任何存储权限，provider 也只暴露 cacheDir/share/ 一处。
     */
    private String shareImageInternal(String base64Png, String fileName, String title) {
        try {
            if (base64Png == null || base64Png.trim().isEmpty()) return "error:图片数据为空";
            String data = base64Png.trim();
            if (data.regionMatches(true, 0, "data:", 0, 5)) {
                String prefix = "data:image/png;base64,";
                if (!data.regionMatches(true, 0, prefix, 0, prefix.length())) {
                    return "error:图片数据格式不支持";
                }
                data = data.substring(prefix.length());
            }
            // 先按原长粗拦（防超大字符串进正则 / 解码），去空白后再按编码上限精拦。
            if (data.length() > MAX_SHARE_PNG_BASE64_CHARS + 262144) return "error:图片太大（上限 4 MB）";
            data = data.replaceAll("\\s+", "");
            if (data.isEmpty()) return "error:图片数据为空";
            if (data.length() > MAX_SHARE_PNG_BASE64_CHARS) return "error:图片太大（上限 4 MB）";
            byte[] png;
            try {
                png = Base64.getDecoder().decode(data);
            } catch (IllegalArgumentException e) {
                return "error:图片数据不是有效的 Base64";
            }
            if (png.length > MAX_SHARE_PNG_BYTES) return "error:图片太大（上限 4 MB）";
            if (png.length <= PNG_MAGIC.length) return "error:图片数据不完整";
            for (int i = 0; i < PNG_MAGIC.length; i++) {
                if (png[i] != PNG_MAGIC[i]) return "error:图片数据不是 PNG";
            }

            File dir = new File(getCacheDir(), "share");
            if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) {
                return "error:无法创建分享临时目录";
            }
            // 内容哈希后缀：不同图不互相覆盖（接收方可能还在读上一张），
            // 同一张图重分享落同一文件，不堆垃圾。中文名保留在后缀之前。
            File file = new File(dir, cleanFileBase(fileName) + "-" + shortHash(png) + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(png);
                out.flush();
                out.getFD().sync();
            } catch (IOException e) {
                return "error:图片写入临时文件失败";
            }
            if (file.length() != png.length) return "error:图片写入临时文件不完整";
            cleanOldShareFiles(dir, file);

            Uri uri;
            try {
                uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", file);
            } catch (Exception e) {
                return "error:无法生成图片分享地址";
            }
            String chooserTitle = cleanTitle(title, "分享图片");
            return runOnUiThreadForResult(() -> {
                if (isFinishing() || isDestroyed()) return "error:应用正在关闭，无法分享";
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("image/png");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.putExtra(Intent.EXTRA_SUBJECT, chooserTitle);
                // ClipData + 授权标志一起给，临时读授权才稳过系统面板转手。
                send.setClipData(ClipData.newRawUri(chooserTitle, uri));
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivity(Intent.createChooser(send, chooserTitle));
                    return "ok";
                } catch (ActivityNotFoundException e) {
                    return "error:没有可接收图片的应用";
                }
            });
        } catch (Exception e) {
            return "error:分享图片失败";
        }
    }

    private String shareTextInternal(String text, String title) {
        try {
            if (text == null || text.trim().isEmpty()) return "error:没有可分享的文字";
            if (text.length() > MAX_SHARE_TEXT_CHARS) return "error:文字太长，无法通过系统面板分享";
            String chooserTitle = cleanTitle(title, "分享文字");
            return runOnUiThreadForResult(() -> {
                if (isFinishing() || isDestroyed()) return "error:应用正在关闭，无法分享";
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                send.putExtra(Intent.EXTRA_SUBJECT, chooserTitle);
                try {
                    startActivity(Intent.createChooser(send, chooserTitle));
                    return "ok";
                } catch (ActivityNotFoundException e) {
                    return "error:没有可接收文字的应用";
                }
            });
        } catch (Exception e) {
            return "error:分享文字失败";
        }
    }

    private String copyTextInternal(String text) {
        try {
            if (text == null || text.isEmpty()) return "error:没有可复制的文字";
            if (text.length() > MAX_SHARE_TEXT_CHARS) return "error:文字太长，无法复制";
            return runOnUiThreadForResult(() -> {
                ClipboardManager clipboard =
                        (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                if (clipboard == null) return "error:剪贴板不可用";
                clipboard.setPrimaryClip(ClipData.newPlainText("夜航", text));
                return "ok";
            });
        } catch (Exception e) {
            return "error:复制失败";
        }
    }

    /**
     * 在 UI 线程执行并同步等真实结果（JS 接口线程不是 UI 线程，UI 线程也不
     * 等 JS 接口，无死锁环）。5 秒未轮到就取消未执行的动作并明说超时，
     * 不让面板在报错之后又自己冒出来。
     */
    private String runOnUiThreadForResult(Callable<String> action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return action.call();
            } catch (Exception e) {
                return "error:操作失败";
            }
        }
        AtomicReference<String> result = new AtomicReference<>("error:操作未能完成");
        AtomicBoolean cancelled = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(1);
        boolean posted = new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (!cancelled.get()) result.set(action.call());
            } catch (Exception e) {
                result.set("error:操作失败");
            } finally {
                done.countDown();
            }
        });
        if (!posted) return "error:操作未能发起";
        try {
            if (!done.await(5, TimeUnit.SECONDS)) {
                cancelled.set(true);
                return "error:系统响应超时，请重试";
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancelled.set(true);
            return "error:操作被中断，请重试";
        }
        return result.get();
    }

    /**
     * 文件名清洗：只取最后一段（去路径），去控制字符与 / \ : * ? " < > |，
     * 剥已有 .png（扩展名由调用方统一补），中文与空格保留；主体截到 50 个
     * 码点（不劈代理对，全中文约 150 字节，远在 255 字节文件名上限内）；
     * 洗空了兜底「夜航分享」。
     */
    private static String cleanFileBase(String fileName) {
        String name = fileName == null ? "" : fileName.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1);
        StringBuilder kept = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || "/\\:*?\"<>|".indexOf(c) >= 0) continue;
            kept.append(c);
        }
        name = kept.toString().trim();
        if (name.toLowerCase(Locale.ROOT).endsWith(".png")) {
            name = name.substring(0, name.length() - 4);
        }
        name = truncateCodePoints(trimDotsAndSpaces(name), 50);
        name = trimDotsAndSpaces(name);
        return name.isEmpty() ? "夜航分享" : name;
    }

    private static String trimDotsAndSpaces(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && (s.charAt(start) == '.' || s.charAt(start) == ' ')) start++;
        while (end > start && (s.charAt(end - 1) == '.' || s.charAt(end - 1) == ' ')) end--;
        return s.substring(start, end);
    }

    private static String truncateCodePoints(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max));
    }

    /** 面板标题：控制字符换空格、截 80 码点，空值用兜底。 */
    private static String cleanTitle(String title, String fallback) {
        if (title == null) return fallback;
        StringBuilder kept = new StringBuilder();
        for (int i = 0; i < title.length(); i++) {
            char c = title.charAt(i);
            kept.append(Character.isISOControl(c) ? ' ' : c);
        }
        String cleaned = truncateCodePoints(kept.toString().trim(), 80).trim();
        return cleaned.isEmpty() ? fallback : cleaned;
    }

    private static String shortHash(byte[] bytes) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < 4; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xff));
        return hex.toString();
    }

    /**
     * 清旧分享文件：删 24 小时前的，其余最多留最近 7 张；刚写好的这张
     * 永不删（按文件名排除）。接收方可能在用户回应用后还读上一张，
     * 所以不做「只留当前一张」。清理失败不挡分享。
     */
    private static void cleanOldShareFiles(File dir, File current) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000;
        List<File> others = new ArrayList<>();
        for (File f : files) {
            if (!f.isFile() || f.getName().equals(current.getName())) continue;
            if (f.lastModified() < cutoff) {
                //noinspection ResultOfMethodCallIgnored
                f.delete();
            } else {
                others.add(f);
            }
        }
        others.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (int i = 7; i < others.size(); i++) {
            //noinspection ResultOfMethodCallIgnored
            others.get(i).delete();
        }
    }

    private void HttpsURLConnectionSafe(String id, String key, String payload) {
        HttpURLConnection c = null;
        try {
            if (key == null || key.trim().isEmpty() || payload == null || payload.length() > 1000000) {
                throw new IOException("请求参数无效");
            }
            // 端点写死，JS 传不进来别的地址；不跟重定向。
            c = (HttpURLConnection) new URL("https://api.deepseek.com/chat/completions").openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(120000);
            c.setRequestMethod("POST");
            c.setRequestProperty("Authorization", "Bearer " + key.trim());
            c.setRequestProperty("Content-Type", "application/json");
            c.setDoOutput(true);
            try (OutputStream out = c.getOutputStream()) {
                out.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String result = "";
            if (in != null) {
                try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = stream.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        if (out.size() > 4000000) throw new IOException("API 响应过大");
                    }
                    result = new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            }
            reply(id, code >= 200 && code < 300, code >= 200 && code < 300 ? result : "HTTP " + code + ": " + result);
        } catch (Exception e) {
            reply(id, false, e.getMessage() == null ? "网络请求失败" : e.getMessage());
        } finally {
            if (c != null) c.disconnect();
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == 10 && picker != null) {
            picker.onReceiveValue(result == RESULT_OK && data != null && data.getData() != null
                    ? new Uri[]{data.getData()} : null);
            picker = null;
        } else if (request == 11) {
            String value = backup;
            backup = null;
            if (result == RESULT_OK && data != null && data.getData() != null && value != null) {
                try (OutputStream out = getContentResolver().openOutputStream(data.getData(), "w")) {
                    if (out == null) throw new IOException("无法打开文件");
                    out.write(value.getBytes(StandardCharsets.UTF_8));
                    Toast.makeText(this, "备份已保存", Toast.LENGTH_SHORT).show();
                } catch (Exception e) {
                    Toast.makeText(this, "保存失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        }
    }

    @Override
    protected void onDestroy() {
        unregisterBackCallback();
        io.shutdownNow();
        widgetIo.shutdown(); // 已排队的镜像写完再停，不掐在半路
        if (web != null) {
            web.removeJavascriptInterface("AndroidBridge");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
