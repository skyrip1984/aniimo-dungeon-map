package local.aniimo.dungeonmap.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

public final class MainActivity extends Activity {
    private SharedPreferences prefs;
    private boolean launched = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = MapRepository.prefs(this);

        if (Settings.canDrawOverlays(this)) {
            requestNotificationAndLaunch();
            return;
        }
        buildPermissionUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!launched && Settings.canDrawOverlays(this)) {
            requestNotificationAndLaunch();
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !launched && !Settings.canDrawOverlays(this)) {
            Ui.enableFullscreen(this);
        }
    }

    private void buildPermissionUi() {
        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.INK);
        root.setGravity(Gravity.CENTER);
        int pad = Ui.dp(this, 28);
        root.setPadding(pad, pad, pad, pad);
        Ui.applyCutoutPadding(root);
        setContentView(root);
        Ui.enableFullscreen(this);
        root.requestApplyInsets();

        TextView title = Ui.text(this, "伊莫摸蛋助手", 24, Ui.TEXT);
        Ui.heading(title);
        title.setGravity(Gravity.CENTER);
        root.addView(title, new LinearLayout.LayoutParams(-1, -2));

        TextView desc = Ui.text(this,
            "需要开启「显示在其他应用上层」权限。\n开启后返回即可直接显示边缘悬浮球，无需停留主页面。",
            14, Ui.MUTED);
        desc.setGravity(Gravity.CENTER);
        desc.setLineSpacing(Ui.dp(this, 4), 1f);
        desc.setPadding(0, Ui.dp(this, 14), 0, Ui.dp(this, 24));
        root.addView(desc, new LinearLayout.LayoutParams(-1, -2));

        Button allow = Ui.button(this, "前往开启悬浮窗权限");
        allow.setBackgroundTintList(ColorStateList.valueOf(Ui.AQUA));
        allow.setTextColor(Ui.INK);
        allow.setOnClickListener(v -> openOverlaySettings());
        root.addView(allow, new LinearLayout.LayoutParams(Ui.dp(this, 220), Ui.dp(this, 48)));
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "请到系统设置允许本 App 显示在其他应用上层", Toast.LENGTH_LONG).show();
        }
    }

    private void requestNotificationAndLaunch() {
        if (Build.VERSION.SDK_INT >= 33
            && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && !prefs.getBoolean("notificationAsked", false)) {
            prefs.edit().putBoolean("notificationAsked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 7);
            return;
        }
        launchOverlayAndFinish();
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == 7 && Settings.canDrawOverlays(this)) {
            launchOverlayAndFinish();
        }
    }

    private void launchOverlayAndFinish() {
        if (launched) return;
        launched = true;
        boolean wasRunning = OverlayService.isRunning();
        try {
            startForegroundService(new Intent(this, OverlayService.class).setAction(OverlayService.START));
            if (!wasRunning) {
                Toast.makeText(this, "伊莫摸蛋助手悬浮球已开启", Toast.LENGTH_SHORT).show();
            }
        } catch (RuntimeException error) {
            launched = false;
            Toast.makeText(this, "暂时无法开启悬浮窗，请重试", Toast.LENGTH_LONG).show();
            buildPermissionUi();
            return;
        }
        finish();
    }
}
