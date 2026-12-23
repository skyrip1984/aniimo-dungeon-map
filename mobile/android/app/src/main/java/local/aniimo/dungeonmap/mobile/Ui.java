package local.aniimo.dungeonmap.mobile;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

final class Ui {
    static final String PREF_THEME = "theme_mode";
    static final String THEME_SYSTEM = "system";
    static final String THEME_LIGHT = "light";
    static final String THEME_DARK = "dark";

    static final class Palette {
        final boolean dark;
        final int bg;
        final int surface;
        final int pickerBg;
        final int surfaceVariant;
        final int pillBg;
        final int pillBorder;
        final int border;
        final int divider;
        final int text;
        final int muted;
        final int accent;
        final int accentContainer;
        final int onAccent;
        final int gold;
        final int danger;
        final int activeGreen;
        final int thumbBg;
        final int halo;

        Palette(boolean dark, int accent, int accentContainer) {
            this.dark = dark;
            this.accent = accent;
            this.accentContainer = accentContainer;
            if (dark) {
                bg = 0xFF121316;
                surface = 0xFF1E2025;
                pickerBg = 0xF21B1D22;
                surfaceVariant = 0xFF2B2E35;
                pillBg = 0xCC1E2025;
                pillBorder = 0x38FFFFFF;
                border = 0x29FFFFFF;
                divider = 0x26FFFFFF;
                text = 0xFFE3E5E9;
                muted = 0xFF9AA0A8;
                onAccent = 0xFF0B1A2E;
                gold = 0xFFF5C04E;
                danger = 0xFFF28B82;
                activeGreen = 0xFF5CE5A5;
                thumbBg = 0xFF14161A;
                halo = 0xCC121316;
            } else {
                bg = 0xFFF5F6F8;
                surface = 0xFFFFFFFF;
                pickerBg = 0xF5FFFFFF;
                surfaceVariant = 0xFFE9EEF5;
                pillBg = 0xE8F7F9FC;
                pillBorder = 0x2E1A1C1E;
                border = 0x1F1A1C1E;
                divider = 0x1F1A1C1E;
                text = 0xFF1A1C1E;
                muted = 0xFF5E646C;
                onAccent = 0xFFFFFFFF;
                gold = 0xFFC47F00;
                danger = 0xFFC5221F;
                activeGreen = 0xFF137333;
                thumbBg = 0xFF22262C;
                halo = 0xD9FFFFFF;
            }
        }
    }

    static boolean isDark(Context c) {
        String mode = MapRepository.prefs(c).getString(PREF_THEME, THEME_SYSTEM);
        if (THEME_DARK.equals(mode)) return true;
        if (THEME_LIGHT.equals(mode)) return false;
        int nightMask = c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return nightMask == Configuration.UI_MODE_NIGHT_YES;
    }

    static void applyActivityTheme(Activity activity) {
        activity.setTheme(isDark(activity) ? R.style.AppTheme_Dark : R.style.AppTheme_Light);
    }

    static Palette palette(Context c) {
        boolean dark = isDark(c);
        int accent = dark ? 0xFF8AB4F8 : 0xFF1A73E8;
        int container = dark ? 0xFF1E3A5F : 0xFFD3E3FD;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                accent = c.getColor(dark
                    ? android.R.color.system_accent1_200
                    : android.R.color.system_accent1_600);
                container = c.getColor(dark
                    ? android.R.color.system_accent1_800
                    : android.R.color.system_accent1_100);
            } catch (RuntimeException ignored) {
                // Keep Material Blue fallback on devices lacking dynamic accent resources.
            }
        }
        return new Palette(dark, accent, container);
    }

    static int dp(Context c, float n) {
        return Math.round(n * c.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable background(Context c, int color, int stroke, float radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radius));
        if (stroke != 0) d.setStroke(dp(c, 1), stroke);
        return d;
    }

    static TextView text(Context c, String value, float size, int color) {
        TextView v = new TextView(c);
        v.setText(value);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setGravity(Gravity.CENTER_VERTICAL);
        v.setFontFeatureSettings("kern");
        return v;
    }

    static Button button(Context c, String value) {
        Palette p = palette(c);
        Button b = new Button(c);
        b.setText(value);
        b.setTextSize(13);
        b.setAllCaps(false);
        b.setTextColor(p.text);
        b.setMinHeight(dp(c, 44));
        b.setMinimumHeight(dp(c, 44));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        b.setStateListAnimator(null);
        b.setBackground(background(c, p.surfaceVariant, 0, 10));
        return b;
    }

    static Button primaryButton(Context c, String value) {
        Palette p = palette(c);
        Button b = button(c, value);
        b.setTextColor(p.onAccent);
        b.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        b.setBackground(background(c, p.accent, 0, 12));
        return b;
    }

    static void styleSwitch(Context c, Switch sw) {
        Palette p = palette(c);
        sw.setTextColor(p.text);
        int[][] states = new int[][]{
            new int[]{android.R.attr.state_checked},
            new int[]{}
        };
        int[] thumbColors = new int[]{p.accent, p.dark ? 0xFFB0B6BE : 0xFF747B84};
        int[] trackColors = new int[]{withAlpha(p.accent, 0x66), p.border};
        sw.setThumbTintList(new ColorStateList(states, thumbColors));
        sw.setTrackTintList(new ColorStateList(states, trackColors));
    }

    static void styleSeekBar(Context c, SeekBar sb) {
        Palette p = palette(c);
        sb.setThumbTintList(ColorStateList.valueOf(p.accent));
        sb.setProgressTintList(ColorStateList.valueOf(p.accent));
        sb.setProgressBackgroundTintList(ColorStateList.valueOf(p.border));
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    static LinearLayout column(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setOrientation(LinearLayout.VERTICAL);
        return v;
    }

    static LinearLayout row(Context c) {
        LinearLayout v = new LinearLayout(c);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    static LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1);
    }

    static void heading(TextView v) {
        v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
    }

    @SuppressWarnings("deprecation")
    static void enableFullscreen(Activity activity) {
        Window window = activity.getWindow();
        if (window == null) return;
        boolean dark = isDark(activity);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = window.getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            window.setAttributes(lp);
        }
        View decor = window.getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = decor != null ? decor.getWindowInsetsController() : null;
            if (controller != null) {
                applySystemBarAppearance(controller, dark);
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            } else if (decor != null) {
                decor.post(() -> {
                    WindowInsetsController deferred = decor.getWindowInsetsController();
                    if (deferred != null) {
                        applySystemBarAppearance(deferred, dark);
                        deferred.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                        deferred.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    }
                });
            }
        } else if (decor != null) {
            int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!dark) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            decor.setSystemUiVisibility(flags);
        }
    }

    private static void applySystemBarAppearance(WindowInsetsController controller, boolean dark) {
        if (Build.VERSION.SDK_INT >= 30) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
        }
    }

    static void applyCutoutPadding(View view) {
        view.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                Insets cut = insets.getInsets(WindowInsets.Type.displayCutout());
                v.setPadding(cut.left, cut.top, cut.right, cut.bottom);
            } else if (Build.VERSION.SDK_INT >= 28 && insets.getDisplayCutout() != null) {
                android.view.DisplayCutout cut = insets.getDisplayCutout();
                v.setPadding(cut.getSafeInsetLeft(), cut.getSafeInsetTop(),
                    cut.getSafeInsetRight(), cut.getSafeInsetBottom());
            } else {
                v.setPadding(0, 0, 0, 0);
            }
            return insets;
        });
    }
}
