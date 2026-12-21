package com.example.teleprompter.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore("teleprompter_settings")

/** 提词器偏好设置 */
data class PromptSettings(
    val fontSizeSp: Float = 30f,
    val lineSpacing: Float = 1.35f,
    val overlayAlpha: Float = 0.72f,
    val autoScroll: Boolean = true,
    val scrollSpeed: Float = 1.0f,
    val showHighlight: Boolean = true,
    val mirrorText: Boolean = false,
    /** 补光/调亮强度 0..1（作用于预览与录制视频） */
    val beautyBrighten: Float = 0.35f,
    /** 美颜磨皮强度 0..1（作用于预览与录制视频） */
    val beautySmooth: Float = 0.30f,
    /** Root 静默安装（需手机已 root；默认开启，未 root 时自动回退系统安装） */
    val rootSilentInstall: Boolean = true
)

class SettingsStore(private val context: Context) {
    private val ds = context.settingsDataStore

    val settings: Flow<PromptSettings> = ds.data.map { p ->
        PromptSettings(
            fontSizeSp = p[KEY_FONT_SIZE] ?: 30f,
            lineSpacing = p[KEY_LINE_SPACING] ?: 1.35f,
            overlayAlpha = p[KEY_ALPHA] ?: 0.72f,
            autoScroll = p[KEY_AUTO_SCROLL] ?: true,
            scrollSpeed = p[KEY_SCROLL_SPEED] ?: 1.0f,
            showHighlight = p[KEY_SHOW_HIGHLIGHT] ?: true,
            mirrorText = p[KEY_MIRROR] ?: false,
            beautyBrighten = p[KEY_BEAUTY_BRIGHTEN] ?: 0.35f,
            beautySmooth = p[KEY_BEAUTY_SMOOTH] ?: 0.30f,
            rootSilentInstall = p[KEY_ROOT_SILENT_INSTALL] ?: true
        )
    }

    suspend fun update(transform: (PromptSettings) -> PromptSettings) {
        ds.edit { p ->
            // 读取当前值
            val current = PromptSettings(
                fontSizeSp = p[KEY_FONT_SIZE] ?: 30f,
                lineSpacing = p[KEY_LINE_SPACING] ?: 1.35f,
                overlayAlpha = p[KEY_ALPHA] ?: 0.72f,
                autoScroll = p[KEY_AUTO_SCROLL] ?: true,
                scrollSpeed = p[KEY_SCROLL_SPEED] ?: 1.0f,
                showHighlight = p[KEY_SHOW_HIGHLIGHT] ?: true,
                mirrorText = p[KEY_MIRROR] ?: false,
                beautyBrighten = p[KEY_BEAUTY_BRIGHTEN] ?: 0.35f,
                beautySmooth = p[KEY_BEAUTY_SMOOTH] ?: 0.30f,
                rootSilentInstall = p[KEY_ROOT_SILENT_INSTALL] ?: true
            )
            val next = transform(current)
            p[KEY_FONT_SIZE] = next.fontSizeSp
            p[KEY_LINE_SPACING] = next.lineSpacing
            p[KEY_ALPHA] = next.overlayAlpha
            p[KEY_AUTO_SCROLL] = next.autoScroll
            p[KEY_SCROLL_SPEED] = next.scrollSpeed
            p[KEY_SHOW_HIGHLIGHT] = next.showHighlight
            p[KEY_MIRROR] = next.mirrorText
            p[KEY_BEAUTY_BRIGHTEN] = next.beautyBrighten
            p[KEY_BEAUTY_SMOOTH] = next.beautySmooth
            p[KEY_ROOT_SILENT_INSTALL] = next.rootSilentInstall
        }
    }

    companion object {
        private val KEY_FONT_SIZE = floatPreferencesKey("font_size")
        private val KEY_LINE_SPACING = floatPreferencesKey("line_spacing")
        private val KEY_ALPHA = floatPreferencesKey("overlay_alpha")
        private val KEY_AUTO_SCROLL = booleanPreferencesKey("auto_scroll")
        private val KEY_SCROLL_SPEED = floatPreferencesKey("scroll_speed")
        private val KEY_SHOW_HIGHLIGHT = booleanPreferencesKey("show_highlight")
        private val KEY_MIRROR = booleanPreferencesKey("mirror_text")
        private val KEY_BEAUTY_BRIGHTEN = floatPreferencesKey("beauty_brighten")
        private val KEY_BEAUTY_SMOOTH = floatPreferencesKey("beauty_smooth")
        private val KEY_ROOT_SILENT_INSTALL = booleanPreferencesKey("root_silent_install")
    }
}
