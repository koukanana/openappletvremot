package com.atvremote.pair;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机拉起守护服务。待机唤醒不走这里，走 GuardService 里的 SCREEN_ON。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent == null ? null : intent.getAction();
        Log.i("BTPairGuard", "boot receiver: " + a);
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.LOCKED_BOOT_COMPLETED".equals(a)
                || "android.intent.action.MY_PACKAGE_REPLACED".equals(a)) {
            GuardService.start(context);
        }
    }
}
