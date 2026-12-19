// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.Context;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Vertical adjustment shared by the official HandSDK 3DoF simulated-arm route. */
final class HandHeight {
    private static final String PREFS = "cv10_hand_calibration";
    private static final String KEY = "vertical_cm";
    private static final int LIMIT = 20;
    private static volatile int cm;

    private HandHeight() {}

    static void load(Context context) {
        cm = clamp(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0));
    }

    private static int clamp(int value) {
        return Math.max(-LIMIT, Math.min(LIMIT, value));
    }

    static float meters() {
        return cm * 0.01f;
    }

    static void addControls(LinearLayout content) {
        Context context = content.getContext();
        load(context);
        TextView value = new TextView(context);
        value.setTextSize(18);
        value.setPadding(0, Math.round(12 * context.getResources().getDisplayMetrics().density), 0, 0);
        value.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        content.addView(value);
        TextView hint = new TextView(context);
        hint.setText("仅用于官方 HandSDK 3DoF 模拟手臂高度微调。正数上移，负数下移，自动保存。");
        content.addView(hint);
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        content.addView(row, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        int[] steps = {-5, -1, 0, 1, 5};
        Runnable refresh = () -> {
            int current = cm;
            String label = current == 0 ? "0 厘米" : (current < 0 ? "下移 " : "上移 ") + Math.abs(current) + " 厘米";
            value.setText("模拟手臂高度：" + label);
            for (int i = 0; i < steps.length; i++) {
                int target = steps[i] == 0 ? 0 : current + steps[i];
                row.getChildAt(i).setEnabled(target != current && Math.abs(target) <= LIMIT);
            }
        };
        for (int step : steps) {
            Button button = new Button(context);
            button.setText(step == 0 ? "归零" : (step < 0 ? "下移 " : "上移 ") + Math.abs(step));
            button.setContentDescription(step == 0 ? "模拟手臂高度归零" : button.getText() + " 厘米");
            button.setOnClickListener(view -> {
                cm = step == 0 ? 0 : clamp(cm + step);
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY, cm).apply();
                refresh.run();
            });
            row.addView(button, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        }
        refresh.run();
    }
}
