package com.termux.app.activities;

import org.junit.Assert;
import org.junit.Test;

/** Pure-logic tests for the Settings external-storage entry: which
 *  permission mechanism applies per Android version, and how the
 *  granted state is decided. */
public class SettingsStorageTest {

    @Test
    public void manageAllFilesAccessFromAndroid11() {
        Assert.assertFalse(SettingsActivity.usesManageAllFilesAccess(29));
        Assert.assertTrue(SettingsActivity.usesManageAllFilesAccess(30));
        Assert.assertTrue(SettingsActivity.usesManageAllFilesAccess(34));
    }

    @Test
    public void grantedStateFollowsPlatformSignal() {
        // Android 11+: only the all-files-access state counts, a stale
        // legacy grant does not.
        Assert.assertTrue(SettingsActivity.isStorageAccessGranted(30, true, false));
        Assert.assertFalse(SettingsActivity.isStorageAccessGranted(30, false, true));
        // Below Android 11: only the legacy runtime grant counts.
        Assert.assertTrue(SettingsActivity.isStorageAccessGranted(29, false, true));
        Assert.assertFalse(SettingsActivity.isStorageAccessGranted(29, true, false));
    }
}
