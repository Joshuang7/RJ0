package com.ths.reader;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机 / 更新 / 定时闹钟 → 重新拉起前台推送服务 */
public class RestartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        try {
            Intent svc = new Intent(ctx, PollService.class);
            svc.setAction("restart");
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc);
            else ctx.startService(svc);
        } catch (Throwable ignored) {}
    }
}
