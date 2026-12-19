package com.antigravity.samsung.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

object ApkInstallHelper {

    fun launchManualInstall(activity: Activity, apkFile: File) {
        if (activity.isFinishing || activity.isDestroyed) return
        if (!apkFile.isFile) {
            Toast.makeText(activity, "安装包文件不存在或已被清理", Toast.LENGTH_LONG).show()
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !activity.packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                activity,
                "请先授予「安装未知应用」权限，然后再次点击升级或回滚",
                Toast.LENGTH_LONG
            ).show()
            runCatching {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}")
                )
                activity.startActivity(permIntent)
            }.onFailure { err ->
                Toast.makeText(
                    activity,
                    "无法打开安装权限设置：${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
            return
        }

        runCatching {
            val uri = FileProvider.getUriForFile(
                activity,
                "${activity.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(intent)
        }.onFailure { err ->
            Toast.makeText(
                activity,
                "无法调起系统安装器：${err.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
