package com.example.teleprompter.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.teleprompter.BuildConfig
import com.example.teleprompter.data.SettingsStore
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 提词器设置页 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(store: SettingsStore, onCheckUpdate: () -> Unit = {}) {
    val settings by store.settings.collectAsState(initial = com.example.teleprompter.data.PromptSettings())
    val scope = rememberCoroutineScope()

    Scaffold(topBar = { TopAppBar(title = { Text("提词设置") }) }) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            SettingSection("文字显示")
            SliderSetting(
                label = "字号",
                value = settings.fontSizeSp,
                valueRange = 18f..44f,
                display = "${settings.fontSizeSp.roundToInt()} sp"
            ) { v -> scope.launch { store.update { it.copy(fontSizeSp = v) } } }

            SliderSetting(
                label = "提词区透明度",
                value = settings.overlayAlpha,
                valueRange = 0.3f..1f,
                display = "${(settings.overlayAlpha * 100).roundToInt()}%"
            ) { v -> scope.launch { store.update { it.copy(overlayAlpha = v) } } }

            SwitchSetting(
                label = "高亮当前朗读文字",
                checked = settings.showHighlight
            ) { v -> scope.launch { store.update { it.copy(showHighlight = v) } } }

            SwitchSetting(
                label = "文字左右镜像（配合前置摄像头）",
                checked = settings.mirrorText
            ) { v -> scope.launch { store.update { it.copy(mirrorText = v) } } }

            Spacer(Modifier.height(16.dp))
            SettingSection("拍摄画面（美颜与补光）")
            SliderSetting(
                label = "补光（画面调亮）",
                value = settings.beautyBrighten,
                valueRange = 0f..1f,
                display = "${(settings.beautyBrighten * 100).roundToInt()}%"
            ) { v -> scope.launch { store.update { it.copy(beautyBrighten = v) } } }

            SliderSetting(
                label = "美颜（磨皮柔肤）",
                value = settings.beautySmooth,
                valueRange = 0f..1f,
                display = "${(settings.beautySmooth * 100).roundToInt()}%"
            ) { v -> scope.launch { store.update { it.copy(beautySmooth = v) } } }

            Text(
                "补光与美颜会同时作用在相机预览和最终录制的视频里，录制页右上角可随时实时微调。补光只轻提中间调、保护黑白场，避免画面发灰起雾；亮环境建议使用默认或更低数值。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(0.6f),
                modifier = Modifier.padding(bottom = 8.dp)
            )
            TextButton(
                onClick = {
                    scope.launch {
                        store.update {
                            it.copy(beautyBrighten = 0.25f, beautySmooth = 0.20f)
                        }
                    }
                }
            ) {
                Text("恢复默认补光（25%）/美颜（20%）")
            }

            Spacer(Modifier.height(16.dp))
            SettingSection("滚动方式")
            SwitchSetting(
                label = "跟随语音自动滚动",
                checked = settings.autoScroll
            ) { v -> scope.launch { store.update { it.copy(autoScroll = v) } } }

            SwitchSetting(
                label = "允许手动上下拖动微调",
                checked = true,
                enabled = false
            ) {}

            Spacer(Modifier.height(16.dp))
            SettingSection("关于与更新")
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("随行提词", fontWeight = FontWeight.Bold)
                    Text(
                        "当前版本 v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(0.6f)
                    )
                }
                Button(onClick = onCheckUpdate) {
                    Text("检查更新")
                }
            }
            SwitchSetting(
                label = "Root 静默安装（需手机已 root）",
                checked = settings.rootSilentInstall
            ) { v -> scope.launch { store.update { it.copy(rootSilentInstall = v) } } }
            Text(
                "开启后，自动更新会通过 Root 直接安装新版本，无需系统安装页确认；首次使用会弹出 Root 授权提示，请选择允许。未 root 或关闭此项时自动回退到系统安装页。录制过程中不会弹出更新。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(0.6f),
                modifier = Modifier.padding(top = 4.dp)
            )

            Text(
                "说明：录制时，提词文字只显示在你自己的屏幕上，不会被录进视频。" +
                    "语音识别使用内置离线模型，建议在安静环境下使用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(0.6f),
                modifier = Modifier.padding(top = 24.dp)
            )
        }
    }
}

@Composable
private fun SettingSection(title: String) {
    Text(
        title,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(vertical = 8.dp)
    )
}

@Composable
private fun SliderSetting(
    label: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    display: String,
    onChange: (Float) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, modifier = Modifier.weight(1f))
            Text(display, color = MaterialTheme.colorScheme.primary)
        }
        Slider(value = value, valueRange = valueRange, onValueChange = onChange)
    }
}

@Composable
private fun SwitchSetting(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}
