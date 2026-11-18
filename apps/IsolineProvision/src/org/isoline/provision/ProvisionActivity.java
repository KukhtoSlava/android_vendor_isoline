/*
 * Copyright (C) 2026 The Isoline Project
 * SPDX-License-Identifier: Apache-2.0
 */

package org.isoline.provision;

import android.app.Activity;
import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;

/**
 * Isoline has no setup wizard: marks the device and this user as set up, disables itself
 * and finishes, so the launcher (the remaining HOME) opens. Everything else is set up in
 * Settings. Same as AOSP's Provision without its device owner provisioning.
 */
public class ProvisionActivity extends Activity {

    private static final String TAG = "IsolineProvision";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Log.i(TAG, "Marking the device and user " + getUserId() + " as set up");
        Settings.Global.putInt(getContentResolver(), Settings.Global.DEVICE_PROVISIONED, 1);
        Settings.Secure.putInt(getContentResolver(), Settings.Secure.USER_SETUP_COMPLETE, 1);

        // Never again for this user: the launcher is HOME from now on.
        getPackageManager().setComponentEnabledSetting(
                new ComponentName(this, ProvisionActivity.class),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP);
        finish();
    }
}
