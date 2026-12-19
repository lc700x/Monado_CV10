// SPDX-License-Identifier: GPL-3.0-or-later
package org.freedesktop.monado.openxr_runtime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;

/** Seamless connect: plugging in the 6DoF locator starts tracking automatically. */
public final class Cv10KitUsbReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if ("org.cv10.monado.SELECT_ROUTE".equals(action)) {
            Cv10KitTrackingService.selectRoute(context, intent.getStringExtra("mode"));
            Cv10KitTrackingService.autoStart(context);
            return;
        }
        boolean attached = UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action);
        boolean permission = action != null && action.endsWith(".KIT_USB_PERMISSION");
        if (!attached && !permission) return;
        UsbDevice device = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (device == null) return;
        if (device.getVendorId() != Cv10KitReport.VENDOR_ID
                || device.getProductId() != Cv10KitReport.PRODUCT_ID) return;
        if (permission && !intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
            android.util.Log.i("Cv10KitAutoStart", "USB permission denied by user");
            return;
        }
        Cv10KitTrackingService.autoStart(context);
    }
}
