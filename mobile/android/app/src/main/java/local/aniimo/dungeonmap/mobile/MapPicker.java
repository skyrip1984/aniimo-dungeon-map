package local.aniimo.dungeonmap.mobile;

import android.content.Context;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class MapPicker extends LinearLayout {
    private final MapRepository repo;
    private final ScrollView scroll;
    private final LinearLayout results;
    private final Runnable selected;
    private final boolean landscape;
    private final Map<Integer, Button> cellButtons = new HashMap<>();

    MapPicker(Context c, Runnable onSelected) {
        super(c);
        repo = MapRepository.get(c);
        selected = onSelected;
        DisplayMetrics dm = c.getResources().getDisplayMetrics();
        landscape = dm.widthPixels > dm.heightPixels;
        setPadding(Ui.dp(c, 8), Ui.dp(c, 4), Ui.dp(c, 8), Ui.dp(c, 6));

        LinearLayout dirPanel = Ui.column(c);
        dirPanel.setGravity(landscape ? Gravity.CENTER_VERTICAL : Gravity.NO_GRAVITY);

        Ui.Palette p = Ui.palette(c);
        LinearLayout headerRow = Ui.row(c);
        TextView title = Ui.text(c, "主入口九宫格", 11, p.muted);
        headerRow.addView(title, new LayoutParams(0, Ui.dp(c, 28), 1f));

        Button allBtn = Ui.button(c, "全部(" + repo.maps.size() + ")");
        allBtn.setTextSize(10);
        allBtn.setMinHeight(Ui.dp(c, 28));
        allBtn.setMinimumHeight(Ui.dp(c, 28));
        allBtn.setPadding(Ui.dp(c, 6), 0, Ui.dp(c, 6), 0);
        allBtn.setOnClickListener(v -> show(-1));
        cellButtons.put(-1, allBtn);
        headerRow.addView(allBtn, new LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 28)));

        if (!repo.outerIslands.isEmpty()) {
            Button outerBtn = Ui.button(c, "外岛");
            outerBtn.setTextSize(10);
            outerBtn.setMinHeight(Ui.dp(c, 28));
            outerBtn.setMinimumHeight(Ui.dp(c, 28));
            outerBtn.setPadding(Ui.dp(c, 6), 0, Ui.dp(c, 6), 0);
            outerBtn.setOnClickListener(v -> show(-2));
            cellButtons.put(-2, outerBtn);
            LayoutParams obp = new LayoutParams(LayoutParams.WRAP_CONTENT, Ui.dp(c, 28));
            obp.leftMargin = Ui.dp(c, 4);
            headerRow.addView(outerBtn, obp);
        }
        dirPanel.addView(headerRow, new LayoutParams(-1, Ui.dp(c, 30)));

        int btnHeight = Ui.dp(c, landscape ? 44 : 40);
        int btnMargin = Ui.dp(c, 2);
        for (int row = 0; row < 3; row++) {
            LinearLayout line = Ui.row(c);
            for (int col = 0; col < 3; col++) {
                int cell = row * 3 + col;
                int count = 0;
                for (MapRepository.Dungeon map : repo.maps) {
                    if (map.entranceCell == cell) count++;
                }
                Button b = Ui.button(c, MapRepository.GRID_CELLS[cell] + (count > 0 ? "\n" + count : ""));
                b.setTextSize(11);
                b.setMinHeight(btnHeight);
                b.setMinimumHeight(btnHeight);
                b.setPadding(Ui.dp(c, 2), 0, Ui.dp(c, 2), 0);
                b.setLineSpacing(0, 0.92f);
                b.setOnClickListener(v -> show(cell));
                b.setEnabled(count > 0);
                if (count == 0) b.setAlpha(.3f);
                cellButtons.put(cell, b);
                LayoutParams bp = new LayoutParams(0, btnHeight, 1f);
                bp.setMargins(btnMargin, btnMargin, btnMargin, btnMargin);
                line.addView(b, bp);
            }
            dirPanel.addView(line, new LayoutParams(-1, LayoutParams.WRAP_CONTENT));
        }

        LinearLayout legend = Ui.row(c);
        legend.setGravity(Gravity.CENTER);
        legend.setPadding(0, Ui.dp(c, 6), 0, 0);

        int legIconSz = Ui.dp(c, 16);
        ImageView entImg = new ImageView(c);
        entImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (repo.entranceIcon() != null) entImg.setImageBitmap(repo.entranceIcon());
        legend.addView(entImg, new LayoutParams(legIconSz, legIconSz));

        TextView entLbl = Ui.text(c, " 正门", 11, MapRepository.ENTRANCE_COLOR);
        legend.addView(entLbl, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        View spacer = new View(c);
        legend.addView(spacer, new LayoutParams(Ui.dp(c, 14), 1));

        ImageView exitImg = new ImageView(c);
        exitImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
        if (repo.exitIcon() != null) exitImg.setImageBitmap(repo.exitIcon());
        legend.addView(exitImg, new LayoutParams(legIconSz, legIconSz));

        TextView exitLbl = Ui.text(c, " 后门", 11, MapRepository.EXIT_COLOR);
        legend.addView(exitLbl, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));

        if (!repo.outerIslands.isEmpty() && repo.boatIcon() != null) {
            View sp2 = new View(c);
            legend.addView(sp2, new LayoutParams(Ui.dp(c, 10), 1));
            ImageView boatImg = new ImageView(c);
            boatImg.setScaleType(ImageView.ScaleType.FIT_CENTER);
            boatImg.setImageBitmap(repo.boatIcon());
            legend.addView(boatImg, new LayoutParams(legIconSz, legIconSz));
            TextView boatLbl = Ui.text(c, " 船", 11, MapRepository.BOAT_COLOR);
            legend.addView(boatLbl, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        }

        dirPanel.addView(legend, new LayoutParams(-1, LayoutParams.WRAP_CONTENT));

        scroll = new ScrollView(c);
        scroll.setVerticalScrollBarEnabled(true);
        results = Ui.column(c);
        results.setPadding(0, Ui.dp(c, 2), 0, Ui.dp(c, 6));
        scroll.addView(results, new ScrollView.LayoutParams(-1, LayoutParams.WRAP_CONTENT));

        if (landscape) {
            setOrientation(HORIZONTAL);
            addView(dirPanel, new LayoutParams(Ui.dp(c, 188), LayoutParams.MATCH_PARENT));
            View divider = new View(c);
            divider.setBackgroundColor(p.divider);
            LayoutParams dp = new LayoutParams(Ui.dp(c, 1), LayoutParams.MATCH_PARENT);
            dp.setMargins(Ui.dp(c, 6), Ui.dp(c, 4), Ui.dp(c, 6), Ui.dp(c, 4));
            addView(divider, dp);
            addView(scroll, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        } else {
            setOrientation(VERTICAL);
            addView(dirPanel, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            View divider = new View(c);
            divider.setBackgroundColor(p.divider);
            LayoutParams dp = new LayoutParams(LayoutParams.MATCH_PARENT, Ui.dp(c, 1));
            dp.setMargins(0, Ui.dp(c, 6), 0, Ui.dp(c, 6));
            addView(divider, dp);
            addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));
        }

        show(-1);
    }

    private void show(int cell) {
        Context c = getContext();
        Ui.Palette p = Ui.palette(c);
        for (Map.Entry<Integer, Button> entry : cellButtons.entrySet()) {
            boolean active = entry.getKey() == cell;
            boolean isOuterBtn = entry.getKey() == -2;
            Button b = entry.getValue();
            int activeColor = isOuterBtn ? p.activeGreen : p.accent;
            int idleColor = isOuterBtn ? p.activeGreen : p.text;
            b.setTextColor(active ? activeColor : idleColor);
            b.setBackground(Ui.background(c, active ? p.accentContainer : p.surfaceVariant, active ? activeColor : 0, 8));
        }

        results.removeAllViews();
        int currentId = MapRepository.prefs(c).getInt("map", 20071);
        List<MapRepository.Dungeon> filtered = new ArrayList<>();
        if (cell == -2) {
            filtered.addAll(repo.outerIslands);
        } else {
            for (MapRepository.Dungeon map : repo.maps) {
                if (cell < 0 || map.entranceCell == cell) {
                    filtered.add(map);
                }
            }
        }

        int cols = 2;
        int thumbHeight = Ui.dp(c, landscape ? 156 : 148);
        int gap = Ui.dp(c, 6);
        int pad = Ui.dp(c, 4);

        for (int i = 0; i < filtered.size(); i += cols) {
            LinearLayout row = Ui.row(c);
            LayoutParams rowParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            if (i > 0) rowParams.topMargin = gap;
            for (int col = 0; col < cols; col++) {
                int idx = i + col;
                LayoutParams cardParams = new LayoutParams(0, thumbHeight, 1f);
                if (col > 0) cardParams.leftMargin = gap;
                if (idx >= filtered.size()) {
                    View spacer = new View(c);
                    spacer.setVisibility(View.INVISIBLE);
                    row.addView(spacer, cardParams);
                    continue;
                }
                MapRepository.Dungeon map = filtered.get(idx);
                boolean isCurrent = map.id == currentId;
                FrameLayout card = new FrameLayout(c);
                card.setPadding(pad, pad, pad, pad);
                card.setBackground(Ui.background(c, p.thumbBg, isCurrent ? p.accent : p.border, 12));
                card.setContentDescription("选择" + map.label());
                card.setFocusable(true);
                card.setClickable(true);
                card.setOnClickListener(v -> {
                    MapRepository.prefs(c).edit().putInt("map", map.id).apply();
                    LiveTrackingState.notifyManualMapSelected(map.id);
                    selected.run();
                });

                ImageView thumbnail = new ImageView(c);
                thumbnail.setScaleType(ImageView.ScaleType.FIT_CENTER);
                thumbnail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                card.addView(thumbnail, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
                repo.bitmap(map, true, thumbnail::setImageBitmap);

                if (map.outerIsland && !map.displayName.isEmpty()) {
                    TextView tag = Ui.text(c, map.displayName, 11, p.text);
                    tag.setPadding(Ui.dp(c, 8), Ui.dp(c, 2), Ui.dp(c, 8), Ui.dp(c, 2));
                    tag.setBackground(Ui.background(c, p.pillBg, p.pillBorder, 8));
                    FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                        LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.LEFT);
                    tlp.setMargins(Ui.dp(c, 4), Ui.dp(c, 4), 0, 0);
                    card.addView(tag, tlp);
                }

                row.addView(card, cardParams);
            }
            results.addView(row, rowParams);
        }
        scroll.scrollTo(0, 0);
    }
}
