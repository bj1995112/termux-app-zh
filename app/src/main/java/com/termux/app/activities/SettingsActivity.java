package com.termux.app.activities;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;

import com.termux.R;
import com.termux.app.TermuxInstaller;
import com.termux.shared.termux.settings.preferences.TermuxAPIAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxFloatAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxTaskerAppSharedPreferences;
import com.termux.shared.termux.settings.preferences.TermuxWidgetAppSharedPreferences;
import com.termux.shared.activity.media.AppCompatActivityUtils;
import com.termux.shared.theme.NightMode;

public class SettingsActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        AppCompatActivityUtils.setNightMode(this, NightMode.getAppNightMode().getName(), true);

        setContentView(R.layout.activity_settings);
        if (savedInstanceState == null) {
            getSupportFragmentManager()
                .beginTransaction()
                .replace(R.id.settings, new RootPreferencesFragment())
                .commit();
        }

        AppCompatActivityUtils.setToolbar(this, com.termux.shared.R.id.toolbar);
        AppCompatActivityUtils.setShowBackButtonInActionBar(this, true);
    }

    @Override
    public boolean onSupportNavigateUp() {
        onBackPressed();
        return true;
    }

    /** Android 11+ gates broad phone-file access behind the "all files
     *  access" system screen; below that the legacy runtime permission
     *  is what grants it. Pure decision, unit-tested. */
    static boolean usesManageAllFilesAccess(int sdkInt) {
        return sdkInt >= Build.VERSION_CODES.R;
    }

    /** Whether phone-file access is currently granted, from the two
     *  platform signals: Environment.isExternalStorageManager() on
     *  Android 11+, the legacy WRITE_EXTERNAL_STORAGE grant below.
     *  Pure decision, unit-tested. */
    static boolean isStorageAccessGranted(int sdkInt, boolean externalStorageManager,
                                          boolean legacyWriteGranted) {
        return usesManageAllFilesAccess(sdkInt)
            ? externalStorageManager : legacyWriteGranted;
    }

    public static class RootPreferencesFragment extends PreferenceFragmentCompat {

        /** "All files access" system screen (Android 11+). Registered in
         *  onCreate, before the fragment is STARTED, as required. */
        private ActivityResultLauncher<Intent> mManageStorageLauncher;
        /** Legacy WRITE_EXTERNAL_STORAGE runtime request (Android < 11). */
        private ActivityResultLauncher<String> mLegacyStorageLauncher;
        /** True while a storage request launched from this screen is
         *  outstanding, so onResume knows to report the outcome. The
         *  system screen does not reliably report grant/deny through
         *  the result code, so the outcome is read from the actual
         *  permission state when the user comes back. */
        private boolean mStorageRequestPending;

        @Override
        public void onSaveInstanceState(@NonNull Bundle outState) {
            super.onSaveInstanceState(outState);
            outState.putBoolean("storage_request_pending", mStorageRequestPending);
        }

        @Override
        public void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            if (savedInstanceState != null) {
                mStorageRequestPending =
                    savedInstanceState.getBoolean("storage_request_pending", false);
            }
            mManageStorageLauncher = registerForActivityResult(
                new ActivityResultContracts.StartActivityForResult(),
                result -> onStorageRequestReturned());
            mLegacyStorageLauncher = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(),
                granted -> onStorageRequestReturned());
        }

        @Override
        public void onCreatePreferences(Bundle savedInstanceState, String rootKey) {
            Context context = getContext();
            if (context == null) return;

            setPreferencesFromResource(R.xml.root_preferences, rootKey);

            // Click listeners are registered synchronously on the main
            // thread: the screen is tappable as soon as it is drawn, so
            // a listener attached later (the old code registered them
            // sequentially on a background thread, external storage
            // seventh) makes the first tap a silent no-op.
            configurePromptStylePreference(context);
            configureDownloadMirrorPreference(context);
            configureStoragePreference();
            configureModelConfigPreference(context);
            configureAiAgentSettingsPreference(context);

            // Only the plugin-existence checks are slow (they read other
            // apps' preferences); they run in the background and post
            // their visibility updates back to the main thread.
            new Thread(() -> {
                boolean apiInstalled =
                    TermuxAPIAppSharedPreferences.build(context, false) != null;
                boolean floatInstalled =
                    TermuxFloatAppSharedPreferences.build(context, false) != null;
                boolean taskerInstalled =
                    TermuxTaskerAppSharedPreferences.build(context, false) != null;
                boolean widgetInstalled =
                    TermuxWidgetAppSharedPreferences.build(context, false) != null;
                if (!isAdded()) return;
                requireActivity().runOnUiThread(() -> {
                    if (!isAdded()) return;
                    setPreferenceVisible("termux_api", apiInstalled);
                    setPreferenceVisible("termux_float", floatInstalled);
                    setPreferenceVisible("termux_tasker", taskerInstalled);
                    setPreferenceVisible("termux_widget", widgetInstalled);
                });
            }).start();
        }

        @Override
        public void onResume() {
            super.onResume();
            refreshDownloadMirrorSummary();
            refreshStorageSummary();
            // Coming back from the system permission screen: report the
            // outcome from the real permission state (see
            // mStorageRequestPending). The ActivityResult callback
            // usually fires first and clears the flag; this covers the
            // cases where it does not.
            if (mStorageRequestPending) onStorageRequestReturned();
        }

        private void setPreferenceVisible(String key, boolean visible) {
            Preference preference = findPreference(key);
            if (preference != null) preference.setVisible(visible);
        }

        /** The download-source summary shows the current preset name, not
         *  the static value from the XML. Refreshed every time the
         *  settings screen is shown (including coming back from the
         *  mirror screen after switching presets). */
        private void refreshDownloadMirrorSummary() {
            Context context = getContext();
            if (context == null) return;
            Preference downloadMirrorPreference = findPreference("download_mirror");
            if (downloadMirrorPreference != null) {
                MirrorSettings.MirrorPreset preset = MirrorSettings.loadPreset(context);
                downloadMirrorPreference.setSummary(MirrorSettings.presetNameResId(preset.id));
            }
        }

        private void configurePromptStylePreference(@NonNull Context context) {
            Preference promptStylePreference = findPreference("prompt_style");
            if (promptStylePreference != null) {
                promptStylePreference.setOnPreferenceClickListener(preference -> {
                    context.startActivity(new Intent(context, PromptStyleActivity.class));
                    return true;
                });
            }
        }

        private void configureDownloadMirrorPreference(@NonNull Context context) {
            Preference downloadMirrorPreference = findPreference("download_mirror");
            if (downloadMirrorPreference != null) {
                downloadMirrorPreference.setOnPreferenceClickListener(preference -> {
                    context.startActivity(new Intent(context, MirrorSettingsActivity.class));
                    return true;
                });
            }
        }

        private void configureModelConfigPreference(@NonNull Context context) {
            Preference modelConfigPreference = findPreference("model_config");
            if (modelConfigPreference != null) {
                modelConfigPreference.setOnPreferenceClickListener(preference -> {
                    context.startActivity(new Intent(context, ModelConfigActivity.class));
                    return true;
                });
            }
        }

        private void configureAiAgentSettingsPreference(@NonNull Context context) {
            Preference aiAgentSettingsPreference = findPreference("ai_agent_settings");
            if (aiAgentSettingsPreference != null) {
                aiAgentSettingsPreference.setOnPreferenceClickListener(preference -> {
                    context.startActivity(new Intent(context, AiAgentSettingsActivity.class));
                    return true;
                });
            }
        }

        // --------------------------------------------------------------
        // External storage (handled here, no bounce through TermuxActivity)
        // --------------------------------------------------------------

        private void configureStoragePreference() {
            Preference storagePreference = findPreference("storage");
            if (storagePreference == null) return;
            refreshStorageSummary();
            storagePreference.setOnPreferenceClickListener(preference -> {
                onStoragePreferenceClicked();
                return true;
            });
        }

        /** Summary follows the actual permission state, refreshed on
         *  every resume (e.g. after granting access in system settings)
         *  instead of the old one-shot "~/storage exists" check. */
        private void refreshStorageSummary() {
            Preference storagePreference = findPreference("storage");
            if (storagePreference == null) return;
            storagePreference.setSummary(isStorageAccessGranted()
                ? R.string.storage_preference_summary_granted
                : R.string.storage_preference_summary_not_granted);
        }

        private boolean isStorageAccessGranted() {
            Context context = getContext();
            if (context == null) return false;
            boolean externalStorageManager = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && Environment.isExternalStorageManager();
            boolean legacyWriteGranted = ContextCompat.checkSelfPermission(context,
                Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            return SettingsActivity.isStorageAccessGranted(Build.VERSION.SDK_INT,
                externalStorageManager, legacyWriteGranted);
        }

        private void onStoragePreferenceClicked() {
            Context context = getContext();
            if (context == null) return;
            if (isStorageAccessGranted()) {
                // Already granted: say so, and make sure ~/storage links
                // exist (setupStorageSymlinks runs its own thread).
                TermuxInstaller.setupStorageSymlinks(context);
                refreshStorageSummary();
                Toast.makeText(context, R.string.storage_preference_already_granted,
                    Toast.LENGTH_SHORT).show();
                return;
            }
            mStorageRequestPending = true;
            if (usesManageAllFilesAccess(Build.VERSION.SDK_INT)) {
                Intent intent = new Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                intent.setData(Uri.parse("package:" + context.getPackageName()));
                try {
                    mManageStorageLauncher.launch(intent);
                } catch (ActivityNotFoundException e) {
                    // Some OEM builds lack the per-app screen; fall back
                    // to the list of all apps with all-files access.
                    try {
                        mManageStorageLauncher.launch(new Intent(
                            Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (ActivityNotFoundException e2) {
                        mStorageRequestPending = false;
                        Toast.makeText(context,
                            R.string.storage_preference_request_failed,
                            Toast.LENGTH_LONG).show();
                    }
                }
            } else {
                mLegacyStorageLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }

        /** A storage request launched from this screen has returned:
         *  read the real permission state, set up ~/storage links on
         *  grant, and tell the user either way. Runs at most once per
         *  request (the pending flag is cleared first). */
        private void onStorageRequestReturned() {
            if (!mStorageRequestPending) return;
            mStorageRequestPending = false;
            Context context = getContext();
            if (context == null) return;
            refreshStorageSummary();
            if (isStorageAccessGranted()) {
                TermuxInstaller.setupStorageSymlinks(context);
                Toast.makeText(context, R.string.storage_preference_granted,
                    Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(context, R.string.storage_preference_not_granted,
                    Toast.LENGTH_LONG).show();
            }
        }
    }

}
