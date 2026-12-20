// SPDX-License-Identifier: BSL-1.0
package org.freedesktop.monado.ipc;

import static org.freedesktop.monado.ipc.Cv10PhonePadLayout.*;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Build;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.TextView;
import java.util.Arrays;

final class Cv10PhonePadView extends FrameLayout {
    interface Input {
        void button(int bit, boolean down);

        void touch(boolean active, float x, float y, boolean edge);

        void recenter();

        void screenshot();

        void volume(float fraction);

        void suspend(boolean suspended);

        default void gamepad(int mode, int[] state) {}

        default boolean paired() {
            return false;
        }

        default int recordingLabel() {
            return 0;
        }

        default void toggleRecording() {}

        /** Realtime swap of the phone controller between the left and right hands. */
        default void swapHands() {}

        /**
         * Long-press switch menu: move the phone hand or turn it off ({@code
         * Cv10ControllerRoles.PHONE_OFF/LEFT/RIGHT}).
         */
        default void switchPhone(int hand) {}

        default boolean canSwitchPhone() {
            return false;
        }

        default int currentPhoneHand() {
            return org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_RIGHT;
        }

        /** Dim the hosting window to black until touched again (overlay only). */
        default boolean canScreenOff() {
            return false;
        }

        default void setScreenOff(boolean off) {}

        /** Return to the Android launcher and leave the active XR application. */
        default boolean canExitApp() {
            return false;
        }

        default void exitApp() {}
    }

    private final Cv10XboxFace xbox;
    private final android.widget.LinearLayout sheet;
    private int mode;
    private boolean menuOpen;
    private final Context resources;
    private final Input input;
    private Button phoneLeftButton, phoneRightButton;
    private boolean padGestureHeld, padButtonHeld, suspended;

    /**
     * False when the phone is assigned to neither hand (other mappings exist, e.g. 6DoF kit): pad
     * controls hidden.
     */
    private boolean phoneAvailable = true;

    private boolean screenOff;
    private final GestureDetector reopen;

    private int dp(int value) {
        return Cv10PhonePadSkin.dp(this, value);
    }

    private String label(int id) {
        return resources.getString(id);
    }

    private Button action(int title, int bit) {
        Button b = new Button(getContext());
        b.setText(label(title));
        b.setAllCaps(false);
        Cv10PhonePadSkin.style(b);
        b.setMaxLines(2);
        b.setPadding(dp(5), 0, dp(5), 0);
        b.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_SP);
        if (bit != 0) {
            b.setOnTouchListener(
                    (v, event) -> {
                        switch (event.getActionMasked()) {
                            case MotionEvent.ACTION_DOWN:
                                b.setPressed(true);
                                setButton(bit, true);
                                break;
                            case MotionEvent.ACTION_UP:
                                b.setPressed(false);
                                setButton(bit, false);
                                b.performClick();
                                break;
                            case MotionEvent.ACTION_CANCEL:
                                b.setPressed(false);
                                setButton(bit, false);
                                break;
                            default:
                                break;
                        }
                        return true;
                    });
            b.setOnClickListener(
                    v -> {
                        // Accessibility or keyboard activation has no MotionEvent.
                        if (b.isAccessibilityFocused() || !b.isInTouchMode()) {
                            input.button(bit, true);
                            input.button(bit, false);
                        }
                    });
        }
        return b;
    }

    private void setButton(int bit, boolean pressed) {
        if (bit == ICv10PhonePad.PAD_CLICK) {
            padButtonHeld = pressed;
            input.button(bit, padGestureHeld || padButtonHeld);
        } else {
            input.button(bit, pressed);
        }
    }

    private final Face face;

    Cv10PhonePadView(Context context, Context resources, Cv10PhonePadLayout layout, Input input) {
        super(context);
        this.input = input;
        this.resources = resources;
        reopen =
                new GestureDetector(
                        context,
                        new GestureDetector.SimpleOnGestureListener() {
                            @Override
                            public boolean onDown(MotionEvent event) {
                                return true;
                            }

                            @Override
                            public boolean onDoubleTap(MotionEvent event) {
                                if (Math.abs(event.getX() - sheet.getWidth() / 2f)
                                                < sheet.getWidth() / 4f
                                        && Math.abs(event.getY() - sheet.getHeight() / 2f)
                                                < sheet.getHeight() / 4f) wakeOrMenu();
                                return true;
                            }

                            @Override
                            public void onLongPress(MotionEvent event) {
                                showSwitchMenu();
                            }
                        });
        setBackgroundColor(Cv10PhonePadSkin.BACKGROUND);
        setClickable(true);
        setElevation(dp(24));
        if (Build.VERSION.SDK_INT >= 35)
            setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH);
        TextView title = new TextView(context);
        title.setText(label(R.string.cv10_pad_title));
        title.setTextColor(Cv10PhonePadSkin.TEXT);
        title.setGravity(Gravity.CENTER);
        title.setTextSize(27);
        TextView hint = new TextView(context);
        hint.setText(label(R.string.cv10_pad_hint));
        hint.setTextColor(Cv10PhonePadSkin.HINT);
        hint.setGravity(Gravity.CENTER);
        hint.setTextSize(15);
        Cv10PhoneTouchpad select =
                new Cv10PhoneTouchpad(
                        context,
                        label(R.string.cv10_pad_accessibility),
                        .32f,
                        0,
                        true,
                        (active, x, y, clicked, transition) -> {
                            if (active) input.touch(true, x, y, transition);
                            if (padGestureHeld != clicked) {
                                padGestureHeld = clicked;
                                input.button(
                                        ICv10PhonePad.PAD_CLICK, padGestureHeld || padButtonHeld);
                            }
                            if (!active) input.touch(false, x, y, transition);
                        });
        select.setOnClickListener(
                v -> {
                    if (!padGestureHeld && !padButtonHeld) {
                        input.button(ICv10PhonePad.PAD_CLICK, true);
                        input.button(ICv10PhonePad.PAD_CLICK, false);
                    }
                });
        View[] controls = new View[CONTROL_COUNT];
        controls[JOYSTICK] = select;
        controls[CENTER] = new View(context);
        controls[HIDE] = new View(context);
        controls[VOLUME] =
                new Cv10PhonePadDock(
                        context,
                        label(R.string.cv10_pad_volume_gestures),
                        label(R.string.pad_hold),
                        input,
                        this::showMenu);
        for (int control : OPTIONAL) {
            controls[control] =
                    action(Cv10PhonePadLayout.label(control), Cv10PhonePadLayout.action(control));
        }
        controls[SCREENSHOT].setOnClickListener(v -> input.screenshot());
        face = new Face(context, layout, title, hint, controls);
        addView(face);
        setOnTouchListener(
                (v, event) -> {
                    if (screenOff && event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        setScreenOff(false);
                        return true;
                    }
                    return false;
                });
        xbox =
                new Cv10XboxFace(
                        context,
                        resources,
                        state -> {
                            if (mode != 0 && !menuOpen && !suspended) input.gamepad(mode, state);
                        },
                        this::showMenu);
        addView(xbox);
        sheet = new android.widget.LinearLayout(context);
        sheet.setOrientation(android.widget.LinearLayout.VERTICAL);
        sheet.setGravity(Gravity.CENTER);
        sheet.setPadding(dp(16), dp(8), dp(16), dp(8));
        sheet.setBackgroundColor(Cv10PhonePadSkin.BACKGROUND);
        addView(sheet);
        xbox.setVisibility(GONE);
        sheet.setVisibility(GONE);
    }

    private void menuTopSpacing() {
        // Keep menu controls clear of the phone camera and status area.
        sheet.addView(
                new View(getContext()), new android.widget.LinearLayout.LayoutParams(-1, dp(64)));
    }

    private void recordingAndScreenshotButtons(
            int recording, Runnable recordingAction, Runnable screenshotAction) {
        if (recording == 0) {
            menuButton(R.string.pad_capture, screenshotAction);
            return;
        }
        android.widget.LinearLayout row = menuRow();
        rowButton(row, recording, false, recordingAction);
        rowButton(row, R.string.pad_capture, false, screenshotAction);
    }

    private void addPhoneHandRow(boolean includeOff, boolean wakeFirst) {
        if (!input.canSwitchPhone()) return;
        android.widget.LinearLayout row = menuRow();
        phoneLeftButton =
                rowButton(
                        row,
                        R.string.pad_phone_left,
                        input.currentPhoneHand()
                                == org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_LEFT,
                        () -> {
                            if (wakeFirst) wakeToMenu();
                            switchPhoneAndClose(
                                    org.freedesktop.monado.auxiliary.Cv10ControllerRoles
                                            .PHONE_LEFT);
                        });
        phoneRightButton =
                rowButton(
                        row,
                        R.string.pad_phone_right,
                        input.currentPhoneHand()
                                == org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_RIGHT,
                        () -> {
                            if (wakeFirst) wakeToMenu();
                            switchPhoneAndClose(
                                    org.freedesktop.monado.auxiliary.Cv10ControllerRoles
                                            .PHONE_RIGHT);
                        });
        if (includeOff) {
            menuButton(
                    R.string.pad_phone_off,
                    () -> {
                        if (wakeFirst) wakeToMenu();
                        switchPhoneAndClose(
                                org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_OFF);
                    });
        }
    }

    void refreshPhoneHand(int hand) {
        if (phoneLeftButton != null)
            Cv10PhonePadSkin.styleSelectedOrNormal(
                    phoneLeftButton,
                    hand == org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_LEFT);
        if (phoneRightButton != null)
            Cv10PhonePadSkin.styleSelectedOrNormal(
                    phoneRightButton,
                    hand == org.freedesktop.monado.auxiliary.Cv10ControllerRoles.PHONE_RIGHT);
    }

    private void screenOffButton() {
        if (!input.canScreenOff()) return;
        menuButton(R.string.pad_screen_off, () -> setScreenOff(true));
    }

    private void exitAppButton() {
        if (!input.canExitApp()) return;
        // Keep the destructive exit action apart from the other menu buttons:
        // a weighted spacer pushes it to the bottom of the screen.
        View spacer = new View(getContext());
        sheet.addView(spacer, new android.widget.LinearLayout.LayoutParams(-1, 0, 1f));
        Button exit = menuButton(R.string.pad_exit_app, input::exitApp);
        Cv10PhonePadSkin.styleDanger(exit);
        android.widget.LinearLayout.LayoutParams params =
                (android.widget.LinearLayout.LayoutParams) exit.getLayoutParams();
        params.bottomMargin = dp(24);
        exit.setLayoutParams(params);
    }

    private void setScreenOff(boolean off) {
        if (screenOff == off) return;
        screenOff = off;
        if (off) {
            cancelControls();
            padGestureHeld = padButtonHeld = false;
            menuOpen = false;
        }
        input.setScreenOff(off);
        updateFace();
    }

    private Button menuButton(int label, Runnable action) {
        Button b = new Button(getContext());
        b.setText(label(label));
        b.setAllCaps(false);
        Cv10PhonePadSkin.style(b);
        b.setOnClickListener(v -> action.run());
        android.widget.LinearLayout.LayoutParams params =
                new android.widget.LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(12);
        sheet.addView(b, params);
        return b;
    }

    private android.widget.LinearLayout menuRow() {
        android.widget.LinearLayout row = new android.widget.LinearLayout(getContext());
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        android.widget.LinearLayout.LayoutParams params =
                new android.widget.LinearLayout.LayoutParams(-1, -2);
        params.bottomMargin = dp(12);
        sheet.addView(row, params);
        return row;
    }

    private Button rowButton(
            android.widget.LinearLayout row, int label, boolean selected, Runnable action) {
        Button b = new Button(getContext());
        b.setText(label(label));
        b.setAllCaps(false);
        Cv10PhonePadSkin.styleSelectedOrNormal(b, selected);
        b.setOnClickListener(v -> action.run());
        android.widget.LinearLayout.LayoutParams params =
                new android.widget.LinearLayout.LayoutParams(0, -2, 1f);
        params.leftMargin = dp(4);
        params.rightMargin = dp(4);
        row.addView(b, params);
        return b;
    }

    private void cancelControls() {
        MotionEvent cancel = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        if (mode == 0) {
            face.dispatchTouchEvent(cancel);
            face.stick.cancelTouch();
        } else {
            xbox.dispatchTouchEvent(cancel);
            xbox.neutral();
        }
        cancel.recycle();
    }

    private void showMenu() {
        if (suspended || menuOpen) return;
        cancelControls();
        menuOpen = true;
        sheet.removeAllViews();
        phoneLeftButton = phoneRightButton = null;
        menuTopSpacing();
        if (phoneAvailable) {
            if (mode != 0) menuButton(R.string.pad_vr, () -> selectMode(0));
            if (mode != 1) menuButton(R.string.pad_xbox, () -> selectMode(1));
            if (input.paired() && mode != 2) menuButton(R.string.pad_pc, () -> selectMode(2));
        }
        recordingAndScreenshotButtons(
                input.recordingLabel(),
                () -> {
                    input.toggleRecording();
                    selectMode(mode);
                },
                () -> {
                    input.screenshot();
                    selectMode(mode);
                });
        addPhoneHandRow(phoneAvailable, false);
        screenOffButton();
        exitAppButton();
        updateFace();
    }

    private void switchPhoneAndClose(int hand) {
        input.switchPhone(hand);
        if (suspended) input.suspend(false);
        // Gamepad modes only exist while the phone is the active controller;
        // fall back to the VR pad so the dock-only face cannot stay hidden.
        if (mode != 0 && !phoneAvailable) mode = 0;
        menuOpen = false;
        updateFace();
        if (mode != 0) input.gamepad(mode, new int[7]);
    }

    private void wakeToMenu() {
        if (suspended) input.suspend(false);
    }

    private void wakeOrMenu() {
        if (!phoneAvailable) showSwitchMenu();
        else input.suspend(false);
    }

    /**
     * Long-press menu while closed/off: switching control stays reachable even though the pad
     * buttons themselves are hidden.
     */
    private void showSwitchMenu() {
        if (menuOpen) return;
        cancelControls();
        menuOpen = true;
        sheet.removeAllViews();
        phoneLeftButton = phoneRightButton = null;
        sheet.setOnTouchListener(null);
        sheet.setOnClickListener(null);
        sheet.setContentDescription(null);
        menuTopSpacing();
        if (phoneAvailable) {
            if (mode != 0)
                menuButton(
                        R.string.pad_vr,
                        () -> {
                            wakeToMenu();
                            selectMode(0);
                        });
            if (mode != 1)
                menuButton(
                        R.string.pad_xbox,
                        () -> {
                            wakeToMenu();
                            selectMode(1);
                        });
            if (input.paired() && mode != 2)
                menuButton(
                        R.string.pad_pc,
                        () -> {
                            wakeToMenu();
                            selectMode(2);
                        });
        }
        recordingAndScreenshotButtons(
                input.recordingLabel(),
                () -> {
                    input.toggleRecording();
                    wakeToMenu();
                    selectMode(mode);
                },
                () -> {
                    wakeToMenu();
                    input.screenshot();
                    selectMode(mode);
                });
        addPhoneHandRow(phoneAvailable, true);
        screenOffButton();
        exitAppButton();
        updateFace();
    }

    void setPhoneAvailable(boolean value) {
        if (phoneAvailable == value) return;
        phoneAvailable = value;
        if (!value) {
            cancelControls();
            padGestureHeld = padButtonHeld = false;
        }
        face.updateVisibility();
        if (!menuOpen) updateSheet();
        updateFace();
    }

    private void selectMode(int selected) {
        mode = selected;
        input.gamepad(mode, new int[7]);
        menuOpen = false;
        updateFace();
    }

    void restoreMode(int selected) {
        mode = selected;
        updateFace();
    }

    void setSuspended(boolean value) {
        if (suspended == value) return;
        if (value) cancelControls();
        suspended = value;
        menuOpen = false;
        padGestureHeld = padButtonHeld = false;
        if (!value) ((Cv10PhonePadDock) face.controls[VOLUME]).refreshVolume();
        updateSheet();
        updateFace();
    }

    /**
     * Sheet content for the suspended state; menus build their own. When the phone is merely
     * unassigned, the face stays up with only the volume/long-press dock visible instead of this
     * sheet.
     */
    private void updateSheet() {
        if (menuOpen) return;
        sheet.removeAllViews();
        phoneLeftButton = phoneRightButton = null;
        if (suspended) {
            TextView hint = new TextView(getContext());
            hint.setText(label(R.string.pad_sleep) + "\n" + label(R.string.pad_wake));
            hint.setTextColor(Cv10PhonePadSkin.TEXT);
            hint.setTextSize(20);
            hint.setGravity(Gravity.CENTER);
            sheet.addView(hint);
            Button restore = menuButton(R.string.pad_restore_control, this::wakeOrMenu);
            android.widget.LinearLayout.LayoutParams size =
                    new android.widget.LinearLayout.LayoutParams(-2, -2);
            size.topMargin = dp(16);
            restore.setLayoutParams(size);
            sheet.setContentDescription(label(R.string.pad_wake));
            sheet.setOnTouchListener((v, event) -> reopen.onTouchEvent(event));
            sheet.setOnClickListener(
                    v -> {
                        if (v.isAccessibilityFocused() || !v.isInTouchMode()) wakeOrMenu();
                    });
        } else {
            sheet.setContentDescription(null);
            sheet.setOnTouchListener(null);
            sheet.setOnClickListener(null);
        }
    }

    private void updateFace() {
        face.setVisibility(!screenOff && !menuOpen && !suspended && mode == 0 ? VISIBLE : GONE);
        xbox.setVisibility(
                phoneAvailable && !screenOff && !menuOpen && !suspended && mode != 0
                        ? VISIBLE
                        : GONE);
        sheet.setVisibility(!screenOff && (menuOpen || suspended) ? VISIBLE : GONE);
        requestLayout();
    }

    void resetPreviewMode() {
        cancelControls();
        mode = 0;
        menuOpen = false;
        setSuspended(false);
        updateFace();
    }

    void refreshLayout() {
        face.updateVisibility();
        face.requestLayout();
    }

    void setControlLayout(Cv10PhonePadLayout layout) {
        if (Arrays.equals(face.layout.toWire(), layout.toWire())) return;
        MotionEvent cancel = MotionEvent.obtain(0, 0, MotionEvent.ACTION_CANCEL, 0, 0, 0);
        dispatchTouchEvent(cancel);
        cancel.recycle();
        face.layout = layout;
        refreshLayout();
    }

    Rect controlArea() {
        return new Rect(face.area);
    }

    Rect controlBounds(int control) {
        return new Rect(face.bounds[control]);
    }

    int minimumControlSize(int control) {
        return dp(control == Cv10PhonePadLayout.JOYSTICK ? 96 : 48);
    }

    @Override
    protected void onMeasure(int wm, int hm) {
        int w = MeasureSpec.getSize(wm), h = MeasureSpec.getSize(hm);
        setMeasuredDimension(w, h);
        int portraitWidth = exact(Math.min(w, h));
        int portraitHeight = exact(Math.max(w, h));
        face.measure(portraitWidth, portraitHeight);
        xbox.measure(portraitHeight, portraitWidth);
        if (menuOpen && mode != 0) sheet.measure(portraitHeight, portraitWidth);
        else sheet.measure(portraitWidth, portraitHeight);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        int w = right - left, h = bottom - top;
        int portrait = portraitRotation(w, h);
        int landscape = w < h ? 90 : 0;
        layoutControls(face, w, h, portrait);
        layoutControls(xbox, w, h, landscape);
        layoutControls(sheet, w, h, menuOpen && mode != 0 ? landscape : portrait);
    }

    // Keep the gamepad geometry valid during rotation and on fixed-orientation activities.
    private static void layoutControls(View view, int width, int height, int degrees) {
        view.layout(0, 0, view.getMeasuredWidth(), view.getMeasuredHeight());
        view.setPivotX(0);
        view.setPivotY(0);
        view.setRotation(degrees);
        view.setTranslationX(degrees == 90 ? width : 0);
        view.setTranslationY(degrees == -90 ? height : 0);
    }

    private int portraitRotation(int width, int height) {
        int rotation = getDisplay() == null ? Surface.ROTATION_0 : getDisplay().getRotation();
        return width <= height ? 0 : rotation == Surface.ROTATION_270 ? 90 : -90;
    }

    private static int exact(int size) {
        return MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
    }

    private final class Face extends ViewGroup {
        private Cv10PhonePadLayout layout;
        private final TextView title, hint;
        private final Cv10PhoneTouchpad stick;
        private final View[] controls;
        private final Rect area = new Rect();
        private final Rect[] bounds = new Rect[Cv10PhonePadLayout.CONTROL_COUNT];

        Face(
                Context context,
                Cv10PhonePadLayout layout,
                TextView title,
                TextView hint,
                View[] controls) {
            super(context);
            this.layout = layout;
            this.title = title;
            this.hint = hint;
            this.controls = controls;
            stick = (Cv10PhoneTouchpad) controls[JOYSTICK];
            stick.setDrawingLayer(this);
            setWillNotDraw(false);
            addView(title);
            addView(hint);
            for (int i = 0; i < controls.length; i++) {
                bounds[i] = new Rect();
                addView(controls[i]);
            }
            updateVisibility();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            stick.drawStick(canvas, stick.getLeft(), stick.getTop());
        }

        void updateVisibility() {
            // Unassigned (other mappings exist, e.g. 6DoF kit): only the
            // bottom volume/long-press dock remains; title, hint and all
            // pad controls hide.
            title.setVisibility(phoneAvailable ? VISIBLE : GONE);
            hint.setVisibility(phoneAvailable ? VISIBLE : GONE);
            for (int i = 0; i < controls.length; i++) {
                controls[i].setVisibility(
                        i == VOLUME || (phoneAvailable && layout.enabled(i)) ? VISIBLE : GONE);
            }
        }

        private int bottomClearance(boolean triggerEnabled) {
            if (triggerEnabled) return dp(26);
            int clearance = dp(64);
            if (Build.VERSION.SDK_INT >= 29) {
                WindowInsets insets = getRootWindowInsets();
                if (insets != null) {
                    android.graphics.Insets gestures = insets.getMandatorySystemGestureInsets();
                    int rotation =
                            portraitRotation(
                                    Cv10PhonePadView.this.getMeasuredWidth(),
                                    Cv10PhonePadView.this.getMeasuredHeight());
                    int edge =
                            rotation == 0
                                    ? gestures.bottom
                                    : rotation == 90 ? gestures.left : gestures.right;
                    clearance = Math.max(clearance, edge + dp(24));
                }
            }
            return clearance;
        }

        @Override
        protected void onMeasure(int width, int height) {
            int w = MeasureSpec.getSize(width), h = MeasureSpec.getSize(height);
            setMeasuredDimension(w, h);
            int inset = Math.min(dp(24), w / 2);
            int labelWidth = exact(w - 2 * inset);
            int labelHeight = MeasureSpec.makeMeasureSpec(Math.max(0, h / 4), MeasureSpec.AT_MOST);
            title.measure(labelWidth, labelHeight);
            hint.measure(labelWidth, labelHeight);

            int top = Math.min(h, dp(46) + title.getMeasuredHeight() + hint.getMeasuredHeight());
            area.set(0, top, w, h);
            boolean triggerEnabled = layout.enabled(TRIGGER);
            int bottom = Math.max(top, h - bottomClearance(triggerEnabled));
            int available = bottom - top;
            int row = Math.min(dp(layout.buttonHeight()), available / 8);
            int volumeTop = bottom - row;
            int rowsTop = volumeTop - 3 * row;
            int triggerHeight =
                    triggerEnabled
                            ? Math.min(dp(layout.triggerHeight()), Math.max(0, available / 3))
                            : 0;
            int triggerTop = rowsTop - triggerHeight;
            int[] grid =
                    layout.right()
                            ? new int[] {
                                Cv10PhonePadLayout.X,
                                Cv10PhonePadLayout.Y,
                                B,
                                A,
                                GRIP_L,
                                LATCH_L,
                                LATCH_R,
                                GRIP_R,
                                MENU,
                                HOME,
                                STICK,
                                SCREENSHOT
                            }
                            : new int[] {
                                Cv10PhonePadLayout.X,
                                Cv10PhonePadLayout.Y,
                                A,
                                B,
                                GRIP_L,
                                LATCH_L,
                                GRIP_R,
                                LATCH_R,
                                STICK,
                                MENU,
                                HOME,
                                SCREENSHOT
                            };
            for (Rect rect : bounds) rect.setEmpty();
            bounds[JOYSTICK].set(inset, top, w - inset, Math.max(top, triggerTop - dp(8)));
            bounds[TRIGGER].set(inset, triggerTop, w - inset, rowsTop);
            bounds[VOLUME].set(inset, volumeTop, w - inset, bottom);
            for (int slot = 0; slot < grid.length; slot++) {
                int control = grid[slot];
                int x = inset + (w - 2 * inset) * (slot % 4) / 4;
                int right = inset + (w - 2 * inset) * (slot % 4 + 1) / 4;
                int y = rowsTop + slot / 4 * row;
                bounds[control].set(x, y, right, y + row);
            }
            for (int i = 0; i < controls.length; i++) {
                Rect rect = bounds[i];
                if (i != VOLUME && !layout.enabled(i)) rect.setEmpty();
                else layout.applyPlacement(i, area, minimumControlSize(i), rect);
                controls[i].measure(exact(rect.width()), exact(rect.height()));
            }
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            int inset = Math.min(dp(24), getWidth() / 2);
            int hintTop = dp(32) + title.getMeasuredHeight();
            title.layout(inset, dp(32), getWidth() - inset, hintTop);
            hint.layout(inset, hintTop, getWidth() - inset, hintTop + hint.getMeasuredHeight());
            for (int i = 0; i < controls.length; i++) {
                Rect rect = bounds[i];
                controls[i].layout(rect.left, rect.top, rect.right, rect.bottom);
            }
        }
    }
}
