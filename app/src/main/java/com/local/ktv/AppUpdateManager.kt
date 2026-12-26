package com.local.ktv

import android.app.Activity
import java.io.File

/**
 * 应用更新占位实现（家用纯净版）：
 * 已禁用向第三方私有服务器（ck.ac19.cn）检查和下载 APK 的功能。
 */
object AppUpdateManager {
    data class Release(
        val version: String,
        val title: String,
        val notes: String,
        val apkUrl: String,
        val apkName: String,
    )

    fun check(
        @Suppress("UNUSED_PARAMETER") currentVersion: String,
        result: (Result<Release?>) -> Unit,
    ) {
        result(Result.success(null))
    }

    fun download(
        @Suppress("UNUSED_PARAMETER") activity: Activity,
        @Suppress("UNUSED_PARAMETER") release: Release,
        @Suppress("UNUSED_PARAMETER") progress: (Int) -> Unit,
        result: (Result<File>) -> Unit,
    ) {
        result(Result.failure(UnsupportedOperationException("家用纯净版已禁用在线更新")))
    }

    fun install(
        @Suppress("UNUSED_PARAMETER") activity: Activity,
        @Suppress("UNUSED_PARAMETER") apk: File,
    ) {
        // 已禁用
    }
}
