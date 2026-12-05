/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-License-Identifier: Apache-2.0
 */

package org.derpfest.customizations.fragment;

import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;

import androidx.preference.ListPreference;
import androidx.preference.Preference;
import androidx.preference.TwoStatePreference;

import com.android.internal.logging.nano.MetricsProto;
import com.android.settings.R;
import com.android.settings.SettingsPreferenceFragment;
import com.android.settings.search.BaseSearchIndexProvider;
import com.android.settingslib.search.SearchIndexable;

import org.derpfest.customizations.utils.DeviceUtils;
import org.derpfest.support.colorpicker.ColorPickerPreference;

@SearchIndexable
public class PulseSettings extends SettingsPreferenceFragment implements
        Preference.OnPreferenceChangeListener {

    private static final String KEY_LOCKSCREEN_PULSE = "lockscreen_pulse_enabled";
    private static final String KEY_NAVBAR_PULSE = "pulse_navbar_enabled";
    private static final String KEY_PULSE_RENDERER = "pulse_renderer";
    private static final String KEY_PULSE_ROUNDED_BARS = "pulse_rounded_bars";
    private static final String KEY_PULSE_COLOR = "pulse_color";
    private static final String KEY_PULSE_CUSTOM_COLOR = "pulse_custom_color";
    private static final String KEY_PULSE_BAR_COUNT = "pulse_bar_count";
    private static final String KEY_PULSE_HEIGHT = "pulse_height_multiplier";
    private static final String KEY_PULSE_HAPTICS = "pulse_haptics_enabled";
    private static final String[] APPEARANCE_KEYS = {
            KEY_PULSE_HAPTICS,
            KEY_PULSE_RENDERER,
            KEY_PULSE_ROUNDED_BARS,
            KEY_PULSE_COLOR,
            KEY_PULSE_CUSTOM_COLOR,
            KEY_PULSE_BAR_COUNT,
            KEY_PULSE_HEIGHT,
    };
    private static final String COLOR_CUSTOM = "custom";
    private static final String RENDERER_SOLID = "solid";
    private static final String RENDERER_CENTER = "center";
    private static final String RENDERER_RETRO = "retro";
    private static final String RENDERER_PARTICLE = "particle";

    private TwoStatePreference mLockscreenPulse;
    private TwoStatePreference mNavbarPulse;
    private boolean mAppearanceEnabled;

    private ListPreference mPulseRenderer;
    private Preference mPulseRoundedBars;
    private ListPreference mPulseColor;
    private ColorPickerPreference mPulseCustomColor;
    private Preference mPulseBarCount;
    private Preference mPulseHaptics;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        addPreferencesFromResource(R.xml.pulse_settings);

        mPulseRenderer = findPreference(KEY_PULSE_RENDERER);
        mPulseRoundedBars = findPreference(KEY_PULSE_ROUNDED_BARS);
        mPulseColor = findPreference(KEY_PULSE_COLOR);
        mPulseCustomColor = findPreference(KEY_PULSE_CUSTOM_COLOR);
        mPulseBarCount = findPreference(KEY_PULSE_BAR_COUNT);
        mPulseHaptics = findPreference(KEY_PULSE_HAPTICS);

        if (mPulseHaptics != null && !DeviceUtils.hasVibrator(getContext())) {
            mPulseHaptics.setVisible(false);
        }

        mLockscreenPulse = findPreference(KEY_LOCKSCREEN_PULSE);
        mNavbarPulse = findPreference(KEY_NAVBAR_PULSE);
        if (mLockscreenPulse != null) {
            mLockscreenPulse.setOnPreferenceChangeListener(this);
        }
        if (mNavbarPulse != null) {
            mNavbarPulse.setOnPreferenceChangeListener(this);
        }
        if (mPulseRenderer != null) {
            mPulseRenderer.setOnPreferenceChangeListener(this);
        }
        if (mPulseColor != null) {
            mPulseColor.setOnPreferenceChangeListener(this);
        }
        updateAppearance(
                mLockscreenPulse != null && mLockscreenPulse.isChecked(),
                mNavbarPulse != null && mNavbarPulse.isChecked());
    }

    @Override
    public boolean onPreferenceChange(Preference preference, Object newValue) {
        if (preference == mLockscreenPulse || preference == mNavbarPulse) {
            final boolean enabled = (Boolean) newValue;
            final boolean lockscreen = preference == mLockscreenPulse
                    ? enabled
                    : mLockscreenPulse != null && mLockscreenPulse.isChecked();
            final boolean navbar = preference == mNavbarPulse
                    ? enabled
                    : mNavbarPulse != null && mNavbarPulse.isChecked();
            updateAppearance(lockscreen, navbar);
        } else if (preference == mPulseRenderer) {
            updatePreferenceVisibility((String) newValue,
                    mPulseColor != null ? mPulseColor.getValue() : null);
        } else if (preference == mPulseColor) {
            updatePreferenceVisibility(
                    mPulseRenderer != null ? mPulseRenderer.getValue() : null,
                    (String) newValue);
        }
        return true;
    }

    /** Style, color, and height apply to every surface, so they stay editable while either is on. */
    private void updateAppearance(boolean lockscreenOn, boolean navbarOn) {
        mAppearanceEnabled = lockscreenOn || navbarOn;
        for (String key : APPEARANCE_KEYS) {
            final Preference pref = findPreference(key);
            if (pref != null) {
                pref.setEnabled(mAppearanceEnabled);
            }
        }
        updatePreferenceVisibility(
                mPulseRenderer != null ? mPulseRenderer.getValue() : null,
                mPulseColor != null ? mPulseColor.getValue() : null);
    }

    /**
     * Rounding is applied by solid lines and centered bars.
     * Retro VU uses hardcoded segment colors and ignores pulse_color.
     * Particle does not draw bars, so bar count has no visible effect.
     */
    private void updatePreferenceVisibility(String rendererValue, String colorValue) {
        if (rendererValue == null) {
            return;
        }

        boolean supportsRounding = RENDERER_SOLID.equals(rendererValue)
                || RENDERER_CENTER.equals(rendererValue);
        boolean supportsColoring = !RENDERER_RETRO.equals(rendererValue);
        boolean supportsBarCount = !RENDERER_PARTICLE.equals(rendererValue);
        boolean customSelected = COLOR_CUSTOM.equals(colorValue);

        if (mPulseRoundedBars != null) {
            mPulseRoundedBars.setVisible(supportsRounding);
        }
        if (mPulseColor != null) {
            mPulseColor.setVisible(supportsColoring);
        }
        if (mPulseBarCount != null) {
            mPulseBarCount.setVisible(supportsBarCount);
        }
        updateCustomColorAvailability(supportsColoring, customSelected);
    }

    private void updateCustomColorAvailability(boolean supportsColoring, boolean customSelected) {
        if (mPulseCustomColor == null) {
            return;
        }
        mPulseCustomColor.setVisible(supportsColoring);
        mPulseCustomColor.setEnabled(mAppearanceEnabled && customSelected);
        if (!supportsColoring) {
            return;
        }
        if (customSelected) {
            mPulseCustomColor.setAutoSummaryEnabled(true);
            final int color = Settings.Secure.getInt(getContentResolver(),
                    Settings.Secure.PULSE_CUSTOM_COLOR, Color.WHITE);
            mPulseCustomColor.setSummary(ColorPickerPreference.convertToARGB(color));
        } else {
            mPulseCustomColor.setAutoSummaryEnabled(false);
            mPulseCustomColor.setSummary(R.string.pulse_custom_color_requires_custom);
        }
    }

    @Override
    public int getMetricsCategory() {
        return MetricsProto.MetricsEvent.DERPFEST;
    }

    public static final BaseSearchIndexProvider SEARCH_INDEX_DATA_PROVIDER =
            new BaseSearchIndexProvider(R.xml.pulse_settings);
}
