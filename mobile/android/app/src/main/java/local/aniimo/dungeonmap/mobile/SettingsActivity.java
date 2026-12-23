package local.aniimo.dungeonmap.mobile;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public final class SettingsActivity extends Activity {
    private SharedPreferences prefs;
    private Button chaosBtn, nightmareBtn, routeABtn, routeBBtn, routeCBtn, trackActionBtn;
    private final LiveTrackingState.Listener trackingListener = s -> {
        if (trackActionBtn != null) {
            boolean on = s != null && s.captureActive;
            trackActionBtn.setText(on ? "停止实时识图与定位" : "开启实时识图与定位");
            trackActionBtn.setTextColor(on ? 0xff3ef5b8 : Ui.AQUA);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = MapRepository.prefs(this);

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.INK);
        Ui.applyCutoutPadding(root);
        setContentView(root);
        Ui.enableFullscreen(this);
        root.requestApplyInsets();

        int pad = Ui.dp(this, 12);
        LinearLayout topBar = Ui.row(this);
        topBar.setPadding(pad, Ui.dp(this, 6), pad, Ui.dp(this, 6));
        Button back = Ui.button(this, "← 返回");
        back.setOnClickListener(v -> finish());
        topBar.addView(back);
        TextView heading = Ui.text(this, "伊莫摸蛋助手 · 设置", 17, Ui.TEXT);
        Ui.heading(heading);
        heading.setPadding(Ui.dp(this, 12), 0, 0, 0);
        topBar.addView(heading, Ui.weight());
        root.addView(topBar, new LinearLayout.LayoutParams(-1, Ui.dp(this, 52)));

        LinearLayout overlayCard = buildOverlayCard();
        LinearLayout trackingCard = buildTrackingCard();
        LinearLayout markerCard = buildMarkerCard();

        DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean landscape = dm.widthPixels > dm.heightPixels;
        if (landscape) {
            LinearLayout columns = Ui.row(this);
            columns.setGravity(android.view.Gravity.TOP);
            columns.setPadding(pad, 0, pad, pad);

            ScrollView leftScroll = new ScrollView(this);
            LinearLayout leftStack = Ui.column(this);
            leftStack.addView(overlayCard);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
            tp.topMargin = Ui.dp(this, 10);
            leftStack.addView(trackingCard, tp);
            leftScroll.addView(leftStack);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -1, 1f);
            lp.rightMargin = Ui.dp(this, 10);
            columns.addView(leftScroll, lp);

            ScrollView rightScroll = new ScrollView(this);
            rightScroll.addView(markerCard);
            LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, -1, 1f);
            columns.addView(rightScroll, rp);

            root.addView(columns, new LinearLayout.LayoutParams(-1, 0, 1f));
        } else {
            ScrollView scroll = new ScrollView(this);
            LinearLayout stack = Ui.column(this);
            stack.setPadding(pad, 0, pad, Ui.dp(this, 24));
            stack.addView(overlayCard);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
            tp.topMargin = Ui.dp(this, 12);
            stack.addView(trackingCard, tp);
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(-1, -2);
            mp.topMargin = Ui.dp(this, 12);
            stack.addView(markerCard, mp);
            scroll.addView(stack);
            root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        }

        LiveTrackingState.addListener(trackingListener);
        refreshButtons();
    }

    @Override
    protected void onDestroy() {
        LiveTrackingState.removeListener(trackingListener);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) Ui.enableFullscreen(this);
    }

    private LinearLayout cardContainer(String title) {
        LinearLayout card = Ui.column(this);
        int p = Ui.dp(this, 14);
        card.setPadding(p, p, p, p);
        card.setBackground(Ui.background(this, Ui.PANEL, 0x3379cabe, 12));
        TextView heading = Ui.text(this, title, 15, Ui.AQUA);
        Ui.heading(heading);
        heading.setPadding(0, 0, 0, Ui.dp(this, 8));
        card.addView(heading);
        return card;
    }

    private LinearLayout buildOverlayCard() {
        LinearLayout card = cardContainer("浮窗设置");
        addSwitch(card, "放开悬浮球后自动贴边吸附", "snap", true);
        addSwitch(card, "极简线框雷达模式（减少遮挡）", "wireframe", true);
        addSwitch(card, "长按粉钻蛋瞬看地图（松手收起）", "peek_enabled", true);
        addSwitch(card, "锁定穿透后自动降低透明度", "lock_auto_dim", true);
        addSlider(card, "锁定穿透透明度", "locked_opacity", 15, 100, 40);
        addSlider(card, "悬浮窗透明度", "opacity", 20, 100, 80);
        addSlider(card, "悬浮窗默认大小", "size", 65, 130, 100);

        Button unlockBtn = Ui.button(this, "解除浮窗锁定");
        unlockBtn.setOnClickListener(v -> {
            if (OverlayService.isRunning()) {
                startService(new Intent(this, OverlayService.class).setAction(OverlayService.UNLOCK));
            }
            Toast.makeText(this, "已解除浮窗锁定", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams up = new LinearLayout.LayoutParams(-1, -2);
        up.topMargin = Ui.dp(this, 8);
        card.addView(unlockBtn, up);

        Button resetPanel = Ui.button(this, "重置浮窗位置与大小（居中）");
        resetPanel.setOnClickListener(v -> {
            prefs.edit()
                .remove("panel.landscape.x").remove("panel.landscape.y")
                .remove("panel.landscape.w").remove("panel.landscape.h")
                .remove("panel.portrait.x").remove("panel.portrait.y")
                .remove("panel.portrait.w").remove("panel.portrait.h")
                .remove("picker.landscape.x").remove("picker.landscape.y")
                .remove("picker.landscape.w").remove("picker.landscape.h")
                .remove("picker.portrait.x").remove("picker.portrait.y")
                .remove("picker.portrait.w").remove("picker.portrait.h")
                .putInt("size", 100)
                .putInt("panel.reset", prefs.getInt("panel.reset", 0) + 1)
                .apply();
            Toast.makeText(this, "已重置为默认居中宽屏浮窗", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.topMargin = Ui.dp(this, 8);
        card.addView(resetPanel, bp);

        Button permission = Ui.button(this, "系统浮窗权限设置");
        permission.setOnClickListener(v -> openOverlaySettings());
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, -2);
        pp.topMargin = Ui.dp(this, 6);
        card.addView(permission, pp);

        Button stopOverlay = Ui.button(this, "关闭悬浮窗");
        stopOverlay.setTextColor(0xffff8a95);
        stopOverlay.setOnClickListener(v -> {
            stopService(new Intent(this, OverlayService.class));
            Toast.makeText(this, "悬浮窗已关闭", Toast.LENGTH_SHORT).show();
            finish();
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = Ui.dp(this, 6);
        card.addView(stopOverlay, sp);

        TextView hint = Ui.text(this,
            "• 拖动边缘悬浮球到左右边缘会自动缩进隐藏\n• 点击悬浮球可在侧边展开选图 / 地图 / 设置 / 关闭\n• 地图展开后可拖动顶部「⋮⋮」移动、拖动右下角双向箭头调大小",
            11, Ui.MUTED);
        hint.setLineSpacing(Ui.dp(this, 2), 1f);
        hint.setPadding(0, Ui.dp(this, 10), 0, 0);
        card.addView(hint);
        return card;
    }

    private LinearLayout buildTrackingCard() {
        LinearLayout card = cardContainer("实时识图与动态路线");
        trackActionBtn = Ui.button(this, LiveTrackingState.isActive() ? "停止实时识图与定位" : "开启实时识图与定位");
        trackActionBtn.setTextColor(LiveTrackingState.isActive() ? 0xff3ef5b8 : Ui.AQUA);
        trackActionBtn.setOnClickListener(v -> {
            if (LiveTrackingState.isActive()) {
                CaptureService.stop(this);
            } else {
                startActivity(new Intent(this, CapturePermissionActivity.class));
            }
        });
        card.addView(trackActionBtn, new LinearLayout.LayoutParams(-1, -2));

        addSwitch(card, "自动跟随人物居中（雷达视角）", "tracking.follow", true);
        addSwitch(card, "实时动态重算路线与撤离建议", "tracking.dynamic_route", true);
        addSwitch(card, "自动识别到地宫时弹出地图", "tracking.auto_expand", false);
        addSliderUnit(card, "外岛后门回船预估耗时", "outer_back_sec", 20, 120, 55, "s");

        TextView note = Ui.text(this,
            "• 仅在手机本地识别画面中的大地图/小地图与左上角倒计时，不保存或上传任何截图\n• 进入地宫后打开一次大地图即可秒匹配，随后自动实时定位并计算撤离时机",
            11, Ui.MUTED);
        note.setLineSpacing(Ui.dp(this, 2), 1f);
        note.setPadding(0, Ui.dp(this, 6), 0, 0);
        card.addView(note);
        return card;
    }

    private LinearLayout buildMarkerCard() {
        LinearLayout card = cardContainer("难度与标记开关");

        TextView diffLabel = Ui.text(this, "地宫难度", 12, Ui.MUTED);
        card.addView(diffLabel);
        LinearLayout diffRow = Ui.row(this);
        chaosBtn = Ui.button(this, "混沌");
        nightmareBtn = Ui.button(this, "恶梦");
        chaosBtn.setOnClickListener(v -> {
            prefs.edit().putInt("difficulty", 6).apply();
            refreshButtons();
        });
        nightmareBtn.setOnClickListener(v -> {
            prefs.edit().putInt("difficulty", 5).apply();
            refreshButtons();
        });
        diffRow.addView(chaosBtn, Ui.weight());
        diffRow.addView(nightmareBtn, Ui.weight());
        card.addView(diffRow);

        addSwitch(card, "显示路线规划", "route.enabled", true);
        LinearLayout routeRow = Ui.row(this);
        routeABtn = Ui.button(this, "A 顺路");
        routeBBtn = Ui.button(this, "B 回门");
        routeCBtn = Ui.button(this, "C 保底/岩");
        routeABtn.setOnClickListener(v -> {
            prefs.edit().putBoolean("route.enabled", true).putInt("route.index", 0).apply();
            refreshButtons();
        });
        routeBBtn.setOnClickListener(v -> {
            prefs.edit().putBoolean("route.enabled", true).putInt("route.index", 1).apply();
            refreshButtons();
        });
        routeCBtn.setOnClickListener(v -> {
            prefs.edit().putBoolean("route.enabled", true).putInt("route.index", 2).apply();
            refreshButtons();
        });
        routeRow.addView(routeABtn, Ui.weight());
        routeRow.addView(routeBBtn, Ui.weight());
        routeRow.addView(routeCBtn, Ui.weight());
        card.addView(routeRow);

        addSwitch(card, "显示房间模块补充点", "supplements", true);
        addSwitch(card, "显示蛋巢", "category.egg", true);
        addSwitch(card, "显示金色宝箱", "category.chest_gold", true);
        addSwitch(card, "显示琉璃宝箱", "category.chest_glass", true);
        addSwitch(card, "显示固定钥匙房（必刷）", "category.key_orange", true);
        addSwitch(card, "显示S2随机钥匙口", "category.key_random", true);
        addSwitch(card, "显示首领·幽黯星法师", "category.stellarys_boss", true);
        addSwitch(card, "显示头目·岩球郎", "category.rock_boss", true);
        addSwitch(card, "显示头目·雷雨蓬蓬羊", "category.raye_boss", true);
        addSwitch(card, "显示限时挑战", "category.challenge", true);
        return card;
    }

    private void refreshButtons() {
        int d = prefs.getInt("difficulty", 6);
        chaosBtn.setTextColor(d == 6 ? Ui.AQUA : Ui.MUTED);
        nightmareBtn.setTextColor(d == 5 ? Ui.AQUA : Ui.MUTED);
        boolean routeOn = prefs.getBoolean("route.enabled", true);
        int ri = prefs.getInt("route.index", 0);
        routeABtn.setTextColor(routeOn && ri == 0 ? 0xff4de8f5 : Ui.MUTED);
        routeBBtn.setTextColor(routeOn && ri == 1 ? 0xfff5c95a : Ui.MUTED);
        routeCBtn.setTextColor(routeOn && ri == 2 ? 0xffff9f5a : Ui.MUTED);
    }

    private void addSwitch(LinearLayout body, String text, String key, boolean fallback) {
        Switch control = new Switch(this);
        control.setText(text);
        control.setTextSize(13);
        control.setTextColor(Ui.TEXT);
        control.setMinHeight(Ui.dp(this, 44));
        control.setChecked(prefs.getBoolean(key, fallback));
        control.setOnCheckedChangeListener((v, checked) -> prefs.edit().putBoolean(key, checked).apply());
        body.addView(control);
    }

    private void addSlider(LinearLayout body, String label, String key, int min, int max, int fallback) {
        addSliderUnit(body, label, key, min, max, fallback, "%");
    }

    private void addSliderUnit(LinearLayout body, String label, String key, int min, int max, int fallback, String unit) {
        int value = Math.max(min, Math.min(max, prefs.getInt(key, fallback)));
        TextView text = Ui.text(this, label + " · " + value + unit, 13, Ui.MUTED);
        text.setPadding(0, Ui.dp(this, 6), 0, 0);
        body.addView(text);
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        slider.setProgress(value - min);
        slider.setContentDescription(label);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar s, int n, boolean user) {
                text.setText(label + " · " + (n + min) + unit);
                if (user) {
                    SharedPreferences.Editor ed = prefs.edit().putInt(key, n + min);
                    if ("size".equals(key)) {
                        ed.remove("panel.landscape.w").remove("panel.landscape.h")
                            .remove("panel.portrait.w").remove("panel.portrait.h");
                    }
                    ed.apply();
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar s) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar s) {
            }
        });
        body.addView(slider, new LinearLayout.LayoutParams(-1, Ui.dp(this, 42)));
    }

    private void openOverlaySettings() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(this, "请到系统设置允许本 App 显示在其他应用上层", Toast.LENGTH_LONG).show();
        }
    }
}
