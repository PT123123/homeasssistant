package com.mihome.console.camera;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** 开机自启：只有已经保存过凭据才拉起服务，避免未配置时空跑。 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent intent) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        if (!CredStore.has(c, CredStore.TOKEN) && !CredStore.has(c, CredStore.USER)) return;
        Intent s = new Intent(c, CameraService.class).setAction(CameraService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            c.startForegroundService(s);
        } else {
            c.startService(s);
        }
    }
}
