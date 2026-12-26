package dev.watchcontact.watch.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import dev.watchcontact.watch.hook.SamsungCameraHook

enum class CameraControllerStatus(val label: String) {
    READY("已恢复可用"),
    COMPONENT_HIDDEN("已安装但被系统隐藏"),
    APP_DISABLED("包体被系统禁用"),
    NOT_INSTALLED("未安装（需补装原版 APK）")
}

/**
 * 三星原生相机控制器（com.samsung.android.watch.cameracontroller）自动检测、恢复与启动器。
 *
 * 解决连小米手机时手表上“没有三星相机控制器”的三种真实场景：
 * 1. PreviewActivity / 表盘复杂功能被 OOBE 禁用 → root pm enable 恢复桌面图标；
 * 2. 整个包对 user 0 被禁用或卸载 → root pm install-existing + pm enable 恢复预装；
 * 3. 固件内缺失 → 明确提示使用 dist/Samsung-CameraController-4.0.00.26.apk 安装。
 */
object CameraControllerLauncher {

    private const val PKG = SamsungCameraHook.TARGET_PACKAGE
    private const val PREVIEW_CLS = "$PKG.PreviewActivity"
    private const val COMP_CLS = "$PKG.complication.CameraControllerComplicationDataSourceService"

    fun inspectStatus(context: Context): CameraControllerStatus {
        val pm = context.packageManager
        val appInfo = try {
            pm.getApplicationInfo(PKG, PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (_: Throwable) {
            return CameraControllerStatus.NOT_INSTALLED
        }
        if (!appInfo.enabled) return CameraControllerStatus.APP_DISABLED

        val compState = try {
            pm.getComponentEnabledSetting(ComponentName(PKG, PREVIEW_CLS))
        } catch (_: Throwable) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        return if (compState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            compState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            compState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        ) {
            CameraControllerStatus.COMPONENT_HIDDEN
        } else {
            CameraControllerStatus.READY
        }
    }

    /** 尝试通过 root 恢复预装包、启用桌面图标与表盘组件（静默可重复调用） */
    fun restoreInBackground(context: Context): CameraControllerStatus {
        val cmd = buildString {
            append("pm install-existing --user 0 $PKG >/dev/null 2>&1; ")
            append("pm enable --user 0 $PKG >/dev/null 2>&1; ")
            append("pm enable --user 0 $PKG/$PREVIEW_CLS >/dev/null 2>&1; ")
            append("pm enable --user 0 $PKG/$COMP_CLS >/dev/null 2>&1")
        }
        try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
        } catch (_: Throwable) {}
        return inspectStatus(context)
    }

    fun isMiWatchCameraInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(dev.watchcontact.watch.hook.HookContracts.PKG_MI_CAMERA, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun launchMiWatchCamera(context: Context): Result<Unit> = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(dev.watchcontact.watch.hook.HookContracts.PKG_MI_CAMERA)
            ?: Intent().apply {
                component = ComponentName(
                    dev.watchcontact.watch.hook.HookContracts.PKG_MI_CAMERA,
                    "com.xiaomi.wear.camera.MainActivity"
                )
            }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun enableAndLaunch(context: Context): Result<CameraControllerStatus> = runCatching {
        var st = inspectStatus(context)
        if (st != CameraControllerStatus.READY) {
            st = restoreInBackground(context)
        }
        if (st == CameraControllerStatus.NOT_INSTALLED) {
            throw IllegalStateException("未检测到原版三星相机控制器，请先安装 dist/Samsung-CameraController-4.0.00.26.apk")
        }
        val launch = Intent().apply {
            component = ComponentName(PKG, PREVIEW_CLS)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(launch)
        st
    }
}
