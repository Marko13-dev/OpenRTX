/*
 * SPDX-FileCopyrightText: Copyright 2020-2026 OpenRTX Contributors
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.openrtx.android;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;

import java.util.Locale;

/** USB permission requests and device listing shared by the activities. */
final class UsbAccess {
    static final String ACTION_PERMISSION = "org.openrtx.android.USB_PERMISSION";
    static final String EXTRA_PURPOSE = "org.openrtx.android.PURPOSE";
    static final int PURPOSE_CONNECT = 1;
    static final int PURPOSE_FLASH = 2;

    private UsbAccess() {}

    /** The result arrives as an ACTION_PERMISSION broadcast carrying purpose. */
    static void requestPermission(Context ctx, UsbDevice device, int purpose) {
        Intent intent = new Intent(ACTION_PERMISSION)
                            .setPackage(ctx.getPackageName())
                            .putExtra(EXTRA_PURPOSE, purpose);
        // The system adds the device and the result to the intent.
        int flags = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                        ? PendingIntent.FLAG_MUTABLE : 0;
        ctx.getSystemService(UsbManager.class).requestPermission(
            device, PendingIntent.getBroadcast(ctx, purpose, intent, flags));
    }

    static int purposeOf(Intent intent) {
        return intent.getIntExtra(EXTRA_PURPOSE, 0);
    }

    static boolean isGranted(Intent intent) {
        return intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
    }

    /** Vendor and product IDs of the attached devices, for error messages. */
    static String describeDevices(UsbManager manager) {
        StringBuilder sb = new StringBuilder();
        for (UsbDevice d : manager.getDeviceList().values()) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(String.format(Locale.ROOT, "%04X:%04X", d.getVendorId(),
                                    d.getProductId()));
        }
        return (sb.length() > 0) ? sb.toString() : "none";
    }
}
