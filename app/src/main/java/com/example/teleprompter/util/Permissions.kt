package com.example.teleprompter.util

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.ManagedActivityResultLauncher
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.core.content.ContextCompat
import android.content.Context

val REQUIRED_PERMISSIONS = buildList {
    add(Manifest.permission.CAMERA)
    add(Manifest.permission.RECORD_AUDIO)
    // Android 9 及以下写入公共相册需要存储权限
    if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
        add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }
}.toTypedArray()

fun allPermissionsGranted(context: Context): Boolean = REQUIRED_PERMISSIONS.all {
    ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
}

/**
 * 权限申请副作用封装。
 * @return 权限是否已全部授予的 State，权限变化会触发重组，便于驱动相机绑定。
 */
@Composable
fun RequestPermissions(
    onGranted: () -> Unit = {},
    onDenied: () -> Unit = {}
): State<Boolean> {
    val context = androidx.compose.ui.platform.LocalContext.current
    val granted = remember { mutableStateOf(allPermissionsGranted(context)) }
    val launcher: ManagedActivityResultLauncher<Array<String>, Map<String, Boolean>> =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val ok = result.values.all { it }
            granted.value = ok
            if (ok) onGranted() else onDenied()
        }

    LaunchedEffect(Unit) {
        if (allPermissionsGranted(context)) {
            granted.value = true
            onGranted()
        } else {
            launcher.launch(REQUIRED_PERMISSIONS)
        }
    }
    return granted
}
