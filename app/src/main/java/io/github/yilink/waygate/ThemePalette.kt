package io.github.yilink.waygate

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import com.google.android.material.color.DynamicColors

/**
 * 主题色管理：支持 Android 12+ 壁纸动态取色（Material You）开关，
 * 以及 6 套内置 Material 3 莫奈风格预设色板，全应用（含询问弹窗）实时生效。
 */
internal enum class ThemeColorPreset(
    val key: String,
    val labelRes: Int,
    val previewLight: Int,
    val previewDark: Int,
    val overlayRes: Int
) {
    BLUE(
        key = "blue",
        labelRes = R.string.theme_preset_blue,
        previewLight = 0xFF2F67D8.toInt(),
        previewDark = 0xFFA8C7FA.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Blue
    ),
    GREEN(
        key = "green",
        labelRes = R.string.theme_preset_green,
        previewLight = 0xFF1E6B45.toInt(),
        previewDark = 0xFF8BD8AC.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Green
    ),
    VIOLET(
        key = "violet",
        labelRes = R.string.theme_preset_violet,
        previewLight = 0xFF6750A4.toInt(),
        previewDark = 0xFFD0BCFF.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Violet
    ),
    AMBER(
        key = "amber",
        labelRes = R.string.theme_preset_amber,
        previewLight = 0xFF9B4A08.toInt(),
        previewDark = 0xFFFFB77C.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Amber
    ),
    ROSE(
        key = "rose",
        labelRes = R.string.theme_preset_rose,
        previewLight = 0xFFB02A55.toInt(),
        previewDark = 0xFFFFB1C5.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Rose
    ),
    MONOCHROME(
        key = "monochrome",
        labelRes = R.string.theme_preset_monochrome,
        previewLight = 0xFF242424.toInt(),
        previewDark = 0xFFE2E2E2.toInt(),
        overlayRes = R.style.ThemeOverlay_Waygate_Monochrome
    );

    fun previewColor(context: Context): Int {
        val isNight = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        return if (isNight) previewDark else previewLight
    }

    companion object {
        fun fromKey(key: String?): ThemeColorPreset =
            entries.firstOrNull { it.key == key } ?: BLUE
    }
}

internal object ThemePalette {
    private const val PREFS_NAME = "waygate_ui_prefs"
    private const val KEY_DYNAMIC_COLOR = "theme_dynamic_color"
    private const val KEY_THEME_PRESET = "theme_color_preset"

    fun isDynamicEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DYNAMIC_COLOR, false)

    fun setDynamicEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DYNAMIC_COLOR, enabled)
            .apply()
    }

    fun getPreset(context: Context): ThemeColorPreset {
        val key = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME_PRESET, ThemeColorPreset.BLUE.key)
        return ThemeColorPreset.fromKey(key)
    }

    fun setPreset(context: Context, preset: ThemeColorPreset) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DYNAMIC_COLOR, false)
            .putString(KEY_THEME_PRESET, preset.key)
            .apply()
    }

    fun currentSummary(context: Context): String =
        if (isDynamicEnabled(context)) {
            context.getString(R.string.theme_color_dynamic)
        } else {
            context.getString(getPreset(context).labelRes)
        }

    fun applyToActivity(activity: Activity) {
        if (isDynamicEnabled(activity)) {
            DynamicColors.applyToActivityIfAvailable(activity)
        } else {
            activity.theme.applyStyle(getPreset(activity).overlayRes, true)
        }
    }
}
