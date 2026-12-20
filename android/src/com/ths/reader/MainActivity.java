package com.ths.reader;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.widget.Toast;
import android.os.Environment;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.app.DownloadManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.SslErrorHandler;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebChromeClient;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.Set;

/**
 * RJ0 容器：
 *  · 打开直接进主界面（服务器地址出厂内置，可在设置里改）
 *  · 后台每 45 秒查一次有没有新帖，有新帖弹系统通知
 *  · 点通知 → 打开 App 并跳到那条帖子
 */
public class MainActivity extends Activity {

    private static final String PREFS = "rj0";
    private static final String KEY_BASE = "base_url";
    private static final String KEY_TOKEN = "token";
    private static final String KEY_SEEN = "seen_ids";
    private static final String DEFAULT_BASE = "http://YOUR_SERVER:8000";
    // 连不上时依次尝试的入口（有些网络会封非标准端口）
    private static final String[] CANDIDATES = new String[]{
            "http://YOUR_SERVER:8000", "http://YOUR_SERVER", "http://YOUR_SERVER:8080"};
    private static final String CHANNEL = "rj0_posts";
    private static final int NOTIFY_ID = 1001;

    private WebView web;
    private SharedPreferences sp;
    private boolean showedSetup = false;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private volatile boolean polling = true;
    private String pendingPostId = null;
    private volatile boolean webCanBack = false;
    private int candIndex = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        createChannel();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#4D0F0B"));

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setSupportMultipleWindows(false);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setAllowFileAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        web.addJavascriptInterface(new Bridge(), "RJ0");
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int p) {
                lastProgress = p;
                if (p >= 60) loadFailed = false;
            }

            @Override
            public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                Log.d("RJ0web", m.message() + " @" + m.lineNumber());
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openExternal(url);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                if (Build.VERSION.SDK_INT >= 24 && request.getUrl() != null) {
                    return openExternal(request.getUrl().toString());
                }
                return false;
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                // 自签证书：只对自家服务器放行
                String host = error == null ? "" : (error.getUrl() == null ? "" : error.getUrl());
                if (host.contains("YOUR_SERVER") || host.contains("joshuang3.bond")) handler.proceed();
                else handler.cancel();
            }

            @Override
            public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
                if (failingUrl != null && failingUrl.startsWith("file://")) return;
                tryNextBase();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (Build.VERSION.SDK_INT >= 23 && request.isForMainFrame()) {
                    String u = request.getUrl() == null ? "" : request.getUrl().toString();
                    if (u.startsWith("file://")) return;
                    tryNextBase();
                }
            }
        });

        root.addView(web, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        registerDownloadReceiver();
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                        android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                        new android.window.OnBackInvokedCallback() {
                            @Override public void onBackInvoked() { handleBack(); }
                        });
            } catch (Throwable ignored) {}
        }
        startPollService();
        askIgnoreBattery();
        web.loadUrl("file:///android_asset/loading.html");

        if (Build.VERSION.SDK_INT >= 33) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1); } catch (Exception ignored) {}
        }

        pendingPostId = intentPostId(getIntent());
        String base = sp.getString(KEY_BASE, "");
        if (base == null || base.isEmpty()) base = DEFAULT_BASE;
        open(base);
        // 轮询已移交 PollService（前台服务），Activity 不再重复轮询
    }

    // ---------------- 通知 ----------------
    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            NotificationChannel ch = new NotificationChannel(CHANNEL, "大哥发帖", NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription("关注的大哥发新帖时提醒");
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        }
    }

    private void notifyNewPost(String author, String text, String postId) {
        String title = (author == null || author.isEmpty()) ? "有新帖" : author;
        String body = text == null ? "" : text.replaceAll("\\s+", " ");
        if (body.length() > 60) body = body.substring(0, 60) + "…";

        Intent it = new Intent(this, MainActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        it.putExtra("post_id", postId);
        PendingIntent pi = PendingIntent.getActivity(this, postId.hashCode(), it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n;
        if (Build.VERSION.SDK_INT >= 26) {
            n = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title).setContentText(body)
                    .setAutoCancel(true).setContentIntent(pi)
                    .setNumber(1)
                    .build();
        } else {
            n = new Notification.Builder(this)
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle(title).setContentText(body)
                    .setAutoCancel(true).setContentIntent(pi)
                    .build();
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(postId.hashCode(), n);
        Log.d("RJ0", "notified post " + postId + " " + title);
    }

    // ---------------- 轮询新帖 ----------------
    private void startPoller() {
        Thread t = new Thread(new Runnable() {
            public void run() {
                while (polling) {
                    try { pollOnce(); } catch (Exception ignored) {}
                    try { Thread.sleep(45_000L); } catch (InterruptedException e) { return; }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** 自己从 /api/bootstrap 取 token，不依赖网页 */
    private String fetchBootstrapToken(String base) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(base + "/api/bootstrap").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            if (c.getResponseCode() != 200) { Log.d("RJ0", "bootstrap " + c.getResponseCode()); c.disconnect(); return ""; }
            BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            c.disconnect();
            String t = new JSONObject(sb.toString()).optString("token", "");
            if (!t.isEmpty()) sp.edit().putString(KEY_TOKEN, t).apply();
            return t;
        } catch (Exception e) {
            Log.d("RJ0", "bootstrap fail: " + e);
            return "";
        }
    }

    private void pollOnce() throws Exception {
        String base = sp.getString(KEY_BASE, DEFAULT_BASE);
        String token = sp.getString(KEY_TOKEN, "");
        if (token.isEmpty()) token = fetchBootstrapToken(base);
        if (token.isEmpty()) { Log.d("RJ0", "poll skip: no token"); return; }

        JSONArray arr = httpJson(base + "/api/posts?limit=6", token);
        if (arr == null) return;

        Set<String> seen = new HashSet<>(sp.getStringSet(KEY_SEEN, new HashSet<String>()));
        int fresh = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.getJSONObject(i);
            String id = String.valueOf(p.optInt("id"));
            if (seen.contains(id)) continue;
            String author = p.optString("author", "");
            String text = p.optString("content", "");
            String clean = p.optString("content_ocr_clean", "");
            if (clean.length() > 0 && !"null".equals(clean)) text = clean;
            if (text == null || "null".equals(text) || text.trim().isEmpty()) text = "发新帖了";
            if (fresh < 3) notifyNewPost(author, text, id);
            fresh++;
            seen.add(id);
        }
        Log.d("RJ0", "poll ok: " + arr.length() + " items, fresh=" + fresh);
        if (fresh > 0) sp.edit().putStringSet(KEY_SEEN, seen).apply();
    }

    private JSONArray httpJson(String url, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(10000);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("Accept", "application/json");
        try {
            if (c.getResponseCode() != 200) return null;
            InputStream in = c.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return new JSONArray(sb.toString());
        } finally {
            c.disconnect();
        }
    }

    // ---------------- 页面 ----------------
    private String intentPostId(Intent it) {
        if (it == null) return null;
        String id = it.getStringExtra("post_id");
        return (id == null || id.isEmpty()) ? null : id;
    }

    @Override
    protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        String id = intentPostId(it);
        if (id != null) {
            pendingPostId = id;
            String base = sp.getString(KEY_BASE, DEFAULT_BASE);
            web.loadUrl(base + "/app/#post/" + id);
        }
    }

    private int lastProgress = 0;
    private boolean loadFailed = false;

    private void open(String base) {
        showedSetup = false;
        for (int i = 0; i < CANDIDATES.length; i++) if (CANDIDATES[i].equals(base)) candIndex = i;
        String url = base + "/app/";
        if (pendingPostId != null) url += "#post/" + pendingPostId;
        lastProgress = 0;
        loadFailed = false;
        final int myIndex = candIndex;
        web.loadUrl(url);
        // watchdog：10 秒内没有任何进度（白屏）就换下一个地址
        ui.postDelayed(new Runnable() {
            public void run() {
                if (candIndex == myIndex && lastProgress < 60 && !showedSetup) {
                    Log.d("RJ0", "watchdog: 4s 无进度，切换下一个地址 (progress=" + lastProgress + ")");
                    tryNextBase();
                }
            }
        }, 4000);
    }

    /** 一个入口打不开就换下一个，全都不行才回设置页 */
    private void tryNextBase() {
        if (candIndex + 1 < CANDIDATES.length) {
            candIndex++;
            final String next = CANDIDATES[candIndex];
            Log.d("RJ0", "fallback -> " + next);
            ui.post(new Runnable() { public void run() { open(next); } });
            return;
        }
        showSetup();
    }

    private void showSetup() {
        if (showedSetup) return;
        showedSetup = true;
        ui.post(new Runnable() { public void run() { web.loadUrl("file:///android_asset/setup.html"); } });
    }

    /** 站外链接（同花顺原帖、图片等）用系统浏览器打开，App 自身页面保持不变 */
    private boolean openExternal(String url) {
        if (url == null) return false;
        if (url.startsWith("http") && (url.contains("YOUR_SERVER") || url.contains("joshuang3.bond"))) {
            return false;   // 自家页面继续用 WebView
        }
        try {
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(url));
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable t) {
            Toast.makeText(this, "没有可打开的应用", Toast.LENGTH_SHORT).show();
        }
        return true;   // 阻止 WebView 自己跳走
    }

    /** 一次授权：让系统不要冻结后台轮询（否则切到别的 App 后推送会变慢） */
    private void askIgnoreBattery() {
        try {
            if (Build.VERSION.SDK_INT < 23) return;
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
            if (sp.getBoolean("asked_battery", false)) return;
            sp.edit().putBoolean("asked_battery", true).apply();
            android.content.Intent it = new android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:" + getPackageName()));
            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Throwable ignored) {}
    }

    private void startPollService() {
        try {
            android.content.Intent svc = new android.content.Intent(this, PollService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
            else startService(svc);
        } catch (Throwable t) {
            android.util.Log.w("RJ0", "start service failed " + t);
        }
    }

    private static final String KEY_DL_ID = "pending_download_id";
    private long dlId = -1;
    private BroadcastReceiver dlReceiver;

    private void startDownload(String url) {
        try {
            if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请允许「显示在其他应用上层」，更新才能自动弹出安装界面", Toast.LENGTH_LONG).show();
                try {
                    android.content.Intent oi = new android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName()));
                    oi.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(oi);
                } catch (Throwable ignored) {}
                return;
            }
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(this, "请先允许「安装未知应用」，再点一次更新", Toast.LENGTH_LONG).show();
                android.content.Intent ai = new android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + getPackageName()));
                ai.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(ai);
                return;
            }
            DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
            req.setTitle("RJ0 更新包");
            req.setMimeType("application/vnd.android.package-archive");
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setDestinationInExternalFilesDir(this, null, "RJ0.apk");
            DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            dlId = dm.enqueue(req);
            sp.edit().putLong(KEY_DL_ID, dlId).apply();   // 交给常驻服务盯完成
            Toast.makeText(this, "正在下载更新…", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "下载失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void registerDownloadReceiver() {
        dlReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, android.content.Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                if (dlId == -1 || id != dlId) return;
                try {
                    sp.edit().remove(KEY_DL_ID).apply();
                    DownloadManager dm2 = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                    Uri uri = dm2.getUriForDownloadedFile(id);
                    android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(it);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this, "安装失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(dlReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(dlReceiver, filter);
        }
    }

    public class Bridge {
        @JavascriptInterface
        public int versionCode() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; }
            catch (Exception e) { return 0; }
        }

        @JavascriptInterface
        public void saveClientId(String cid) {
            if (cid != null && !cid.isEmpty()) sp.edit().putString("client_id", cid).apply();
        }

        @JavascriptInterface
        public void saveEdition(String ed) {
            if (ed != null && !ed.isEmpty()) sp.edit().putString("edition", ed).apply();
        }

        @JavascriptInterface
        public void testNotify() {
            try {
                Intent it = new Intent(MainActivity.this, PollService.class);
                it.setAction("test_notify");
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(it); else startService(it);
                Toast.makeText(MainActivity.this, "已发送测试通知，请看通知栏", Toast.LENGTH_SHORT).show();
            } catch (Throwable t) {
                Toast.makeText(MainActivity.this, "测试通知失败：" + t, Toast.LENGTH_LONG).show();
            }
        }

        @JavascriptInterface
        public void setCanBack(boolean v) { webCanBack = v; }

        @JavascriptInterface
        public void openUrl(String url) {
            ui.post(new Runnable() { public void run() { openExternal(url); } });
        }

        @JavascriptInterface
        public void installUpdate(String url) {
            startDownload(url);
        }

        @JavascriptInterface
        public void retry() {
            ui.post(new Runnable() { public void run() { open(CANDIDATES[candIndex]); } });
        }

        @JavascriptInterface
        public String versionName() {
            try { return getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
            catch (Exception e) { return ""; }
        }

        @JavascriptInterface
        public String saved() { return sp.getString(KEY_BASE, ""); }

        @JavascriptInterface
        public void saveToken(String t) {
            if (t != null && !t.isEmpty()) sp.edit().putString(KEY_TOKEN, t).apply();
        }

        @JavascriptInterface
        public void reset() {
            sp.edit().remove(KEY_BASE).apply();
            ui.post(new Runnable() { public void run() { showSetup(); } });
        }

        @JavascriptInterface
        public void save(String url) {
            if (url == null) return;
            String u = url.trim();
            if (u.isEmpty()) return;
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://" + u;
            while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
            sp.edit().putString(KEY_BASE, u).apply();
            final String target = u;
            ui.post(new Runnable() { public void run() { open(target); } });
        }
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (web == null || showedSetup) { super.onBackPressed(); return; }
        // 同步判断：网页里只要有可回退的历史（页面切换/弹窗都压了历史），就交给 WebView 回退
        if (webCanBack) {
            android.util.Log.d("RJ0", "back -> web.__doBack()");
            web.evaluateJavascript("window.__doBack && window.__doBack()", null);
            return;
        }
        android.util.Log.d("RJ0", "back -> moveTaskToBack");
        moveTaskToBack(true);
    }

    @Override
    protected void onDestroy() {
        polling = false;
        super.onDestroy();
    }
}
