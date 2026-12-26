package com.ths.reader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 前台常驻服务：像微信一样，App 不用打开也能收到博主新帖通知。
 * 每 20 秒拉一次最新帖子，发现新帖就单独弹一条通知。
 */
public class PollService extends Service {

    public static final String PREFS = "rj0";
    public static final String CHANNEL = "rj0_posts";
    public static final String CHANNEL_ONGOING = "rj0_ongoing";
    private static final int ONGOING_ID = 1001;
    private static final long INTERVAL = 1_000L;   // 长轮询返回后立刻再挂
    private static final String TAG = "RJ0";

    private android.os.PowerManager.WakeLock wakeLock;
    private Handler handler;
    private Runnable loop;
    private volatile boolean running = false;

    @Override
    public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        try {
            android.os.PowerManager pm = (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "RJ0:poll");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Throwable ignored) {}
        createChannels();
    }

    private void acquireWake() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {}
    }

    private void scheduleRestart(long delayMs) {
        try {
            android.app.AlarmManager am = (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent it = new Intent(this, RestartReceiver.class);
            it.setAction("com.ths.reader.RESTART_POLL");
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getBroadcast(this, 9001, it, flags);
            long at = System.currentTimeMillis() + delayMs;
            if (Build.VERSION.SDK_INT >= 23)
                am.setExactAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi);
            else
                am.set(android.app.AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉 App：立刻预约复活并尝试重新拉起服务
        scheduleRestart(3000);
        try {
            Intent svc = new Intent(this, PollService.class);
            svc.setAction("restart");
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
        } catch (Throwable ignored) {}
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(ONGOING_ID, buildOngoing(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(ONGOING_ID, buildOngoing());
        }
        acquireWake();
        if (intent != null && "test_notify".equals(intent.getAction())) {
            java.text.SimpleDateFormat u = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
            u.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            notifyPost("测试大哥", "这是一条测试通知，能看到说明通知通道正常",
                    "test-" + System.currentTimeMillis(), u.format(new java.util.Date()));
            return START_STICKY;
        }
        if (!running) {
            running = true;
            loop = new Runnable() {
                @Override
                public void run() {
                    new Thread(new Runnable() {
                        public void run() {
                            try { checkPendingDownload(); } catch (Throwable x) { Log.w(TAG, "dl err " + x); }
                            try { pollOnce(); } catch (Throwable x) { Log.w(TAG, "poll err " + x); }
                            try { pollNotices(); } catch (Throwable x) { Log.w(TAG, "notice err " + x); }
                            acquireWake();
                            scheduleRestart(15 * 60 * 1000L);   // 无论发生什么，15 分钟后自查复活
                            // 等这一轮（长轮询最多 25 秒）结束后再排下一轮，避免线程堆积
                            handler.postDelayed(loop, 800);
                        }
                    }).start();
                }
            };
            handler.postDelayed(loop, 3000);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        scheduleRestart(5000);
        if (handler != null && loop != null) handler.removeCallbacks(loop);
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    // ---------------- 通知 ----------------
    private void createChannels() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel posts = new NotificationChannel(CHANNEL, "博主新帖", NotificationManager.IMPORTANCE_HIGH);
        posts.setDescription("关注的博主发帖时提醒");
        nm.createNotificationChannel(posts);

        NotificationChannel on = new NotificationChannel(CHANNEL_ONGOING, "后台监控", NotificationManager.IMPORTANCE_MIN);
        on.setDescription("保持后台接收新帖");
        nm.createNotificationChannel(on);
    }

    private Notification buildOngoing() {
        Intent it = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ONGOING);
        else b = new Notification.Builder(this);
        return b.setContentTitle("RJ0 正在监控")
                .setContentText("有新帖会立刻提醒你")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pi)
                .setOngoing(true)
                .setPriority(Notification.PRIORITY_MIN)
                .build();
    }

    /** 帖子发布时间是否在最近 N 分钟内（避免重装后补发历史帖） */
    private boolean isRecent(String iso, int minutes) {
        try {
            if (iso == null || iso.length() < 19) return false;
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            long t = f.parse(iso.substring(0, 19)).getTime();
            return System.currentTimeMillis() - t <= minutes * 60L * 1000L;
        } catch (Throwable e) {
            return false;
        }
    }

    private String localHHmm(String iso) {
        try {
            java.text.SimpleDateFormat in = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
            in.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
            java.util.Date d = in.parse(iso.substring(0, 19));
            java.text.SimpleDateFormat out = new java.text.SimpleDateFormat("HH:mm:ss");
            out.setTimeZone(java.util.TimeZone.getTimeZone("Asia/Shanghai"));
            return out.format(d);
        } catch (Throwable t) {
            return "";
        }
    }

    private void notifyPost(String author, String text, String postId, String isoTime) {
        String hm = localHHmm(isoTime == null ? "" : isoTime);
        String title = (author == null || author.isEmpty()) ? "新帖" : author;
        if (!hm.isEmpty()) title = title + "  " + hm + " 发帖";
        String body = text == null ? "" : text.replaceAll("\\s+", " ");
        if (body.length() > 60) body = body.substring(0, 60) + "…";

        Intent it = new Intent(this, MainActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        it.putExtra("post_id", postId);
        PendingIntent pi = PendingIntent.getActivity(this, postId.hashCode(), it,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL);
        else b = new Notification.Builder(this);
        Notification n = b.setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle(title).setContentText(body)
                .setAutoCancel(true).setContentIntent(pi)
                .setPriority(Notification.PRIORITY_HIGH)
                .build();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(postId.hashCode(), n);
        Log.d(TAG, "notified post " + postId + " " + title);
    }

    // ---------------- 自动安装 ----------------
    private void checkPendingDownload() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long id = sp.getLong("pending_download_id", -1);
        if (id < 0) return;
        try {
            android.app.DownloadManager dm =
                    (android.app.DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
            android.database.Cursor c = dm.query(
                    new android.app.DownloadManager.Query().setFilterById(id));
            if (c == null) return;
            boolean done = false, failed = false;
            if (c.moveToFirst()) {
                int st = c.getInt(c.getColumnIndexOrThrow(
                        android.app.DownloadManager.COLUMN_STATUS));
                done = st == android.app.DownloadManager.STATUS_SUCCESSFUL;
                failed = st == android.app.DownloadManager.STATUS_FAILED;
            }
            c.close();
            if (failed) {
                sp.edit().remove("pending_download_id").apply();
                Log.w(TAG, "download failed");
                return;
            }
            if (!done) return;

            sp.edit().remove("pending_download_id").apply();
            if (Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(this)) {
                android.content.Intent oi = new android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + getPackageName()));
                oi.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(oi);
                return;
            }
            if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
                // 没有安装权限：直接跳到授权页
                android.content.Intent ai = new android.content.Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:" + getPackageName()));
                ai.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(ai);
                return;
            }
            android.net.Uri uri = dm.getUriForDownloadedFile(id);
            android.content.Intent it = new android.content.Intent(android.content.Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
            Log.d(TAG, "auto install launched");
        } catch (Throwable e) {
            Log.w(TAG, "auto install err " + e);
        }
    }

    // ---------------- 轮询 ----------------
    private void pollOnce() throws Exception {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String base = sp.getString("base_url", "http://YOUR_SERVER:8000");
        String token = sp.getString("token", "");
        if (token.isEmpty()) {
            token = fetchBootstrapToken(base);
            if (!token.isEmpty()) sp.edit().putString("token", token).apply();
        }

        long lastId = sp.getLong("last_post_id", 0);

        // 游标自愈：如果本地记录比服务端最大 id 还大（换库/删帖/id 复用都会造成），回正
        try {
            JSONObject mx = httpJsonObject(base + "/api/posts/max-id", token);
            long serverMax = mx == null ? 0 : mx.optLong("max_id", 0);
            if (serverMax > 0 && lastId > serverMax) {
                Log.w(TAG, "cursor reset: local=" + lastId + " server=" + serverMax);
                sp.edit().putLong("last_post_id", serverMax).apply();
                sp.edit().putStringSet("seen_ids", new java.util.HashSet<String>()).apply();
                lastId = serverMax;
            }
        } catch (Throwable ignored) {}
        if (lastId == 0) {
            // 首次运行：建基线，同时补发最近 15 分钟内的帖子（重装后不丢刚发的）
            JSONArray recent = httpJson(base + "/api/posts?limit=30", token);
            if (recent != null && recent.length() > 0) {
                long maxNow = 0;
                long nowMs = System.currentTimeMillis();
                for (int i = 0; i < recent.length(); i++) {
                    JSONObject p = recent.getJSONObject(i);
                    long pid = p.optLong("id", 0);
                    if (pid > maxNow) maxNow = pid;
                    String iso = p.optString("published_at", "");
                    if (iso.length() >= 19) {
                        try {
                            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss");
                            f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                            long t = f.parse(iso.substring(0, 19)).getTime();
                            if (nowMs - t <= 15 * 60 * 1000) {
                                notifyPost(p.optString("author", ""), p.optString("content", ""),
                                        String.valueOf(pid), iso);
                            }
                        } catch (Exception ignored) {}
                    }
                }
                sp.edit().putLong("last_post_id", maxNow).apply();
                sp.edit().putBoolean("first_run", true).apply();
                Log.d(TAG, "first run, baseline id=" + maxNow);
                return;
            }
        }
        JSONArray arr = httpJson(base + "/api/posts/wait?after_id=" + lastId + "&timeout=25", token);
        if (arr == null) return;

        java.util.Set<String> seen = new java.util.HashSet<>(
                sp.getStringSet("seen_ids", new java.util.HashSet<String>()));
        int fresh = 0;
        long maxId = lastId;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject p = arr.getJSONObject(i);
            long pid = p.optLong("id", 0);
            if (pid < lastId) continue;
            if (seen.contains(String.valueOf(pid))) { if (pid > maxId) maxId = pid; continue; }
            String iso = p.optString("published_at", p.optString("first_seen_at", ""));
            if (!isRecent(iso, 45)) {          // 老帖（重装/补历史）不再弹通知
                if (pid > maxId) maxId = pid;
                continue;
            }
            String author = p.optString("author", "");
            String text = p.optString("content", "");
            if (text == null || text.isEmpty()) text = p.optString("image_digest", "");
            notifyPost(author, text, String.valueOf(pid), p.optString("published_at", p.optString("first_seen_at", "")));
            seen.add(String.valueOf(pid));
            if (pid > maxId) maxId = pid;
            fresh++;
            if (fresh >= 10) break;
        }
        if (maxId > lastId) sp.edit().putLong("last_post_id", maxId).apply();
        // 只保留最近 400 个已推送 id
        if (seen.size() > 400) {
            java.util.List<String> list = new java.util.ArrayList<>(seen);
            java.util.Collections.sort(list);
            java.util.Set<String> keep = new java.util.HashSet<>(list.subList(list.size() - 300, list.size()));
            seen = keep;
        }
        sp.edit().putStringSet("seen_ids", seen).apply();
        Log.d(TAG, "poll ok: " + arr.length() + " items, fresh=" + fresh);
    }

    private String fetchBootstrapToken(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "/api/bootstrap").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code != 200) return "";
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return new JSONObject(sb.toString()).optString("token", "");
        } catch (Throwable t) {
            return "";
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private JSONObject httpJsonObject(String url, String token) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(10000);
            if (!token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
            try {
                SharedPreferences p2 = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
                String cid = p2.getString("client_id", "");
                String ed = p2.getString("edition", "");
                if (!cid.isEmpty()) c.setRequestProperty("X-Client-Id", cid);
                if (!ed.isEmpty()) c.setRequestProperty("X-Edition", ed);
            } catch (Throwable ignored) {}
            if (c.getResponseCode() != 200) return null;
            BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return new JSONObject(sb.toString());
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void pollNotices() {
        SharedPreferences sp = getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String base = sp.getString("base_url", "http://YOUR_SERVER:8000");
        String token = sp.getString("token", "");
        if (base.isEmpty()) return;
        long lastNid = sp.getLong("last_notice_id", 0);
        JSONArray arr = httpJson(base + "/api/notices?after_id=" + lastNid + "&limit=10", token);
        if (arr == null || arr.length() == 0) return;
        long maxNid = lastNid;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject n = arr.optJSONObject(i);
            if (n == null) continue;
            long nid = n.optLong("id", 0);
            if (nid <= maxNid) { maxNid = Math.max(maxNid, nid); continue; }
            maxNid = nid;
            notifyPost(n.optString("title", "系统提示"), n.optString("body", ""),
                    "notice-" + nid, "");
        }
        sp.edit().putLong("last_notice_id", maxNid).apply();
    }

    private JSONArray httpJson(String url, String token) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(12000);
            c.setRequestProperty("Accept-Encoding", "gzip");
            if (!token.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + token);
            int code = c.getResponseCode();
            if (code != 200) { Log.w(TAG, "http " + code); return null; }
            java.io.InputStream in = c.getInputStream();
            if ("gzip".equalsIgnoreCase(c.getContentEncoding())) {
                in = new java.util.zip.GZIPInputStream(in);
            }
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
            return new JSONArray(sb.toString());
        } catch (Throwable t) {
            Log.w(TAG, "http err " + t);
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }
}
