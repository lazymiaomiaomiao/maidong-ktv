package com.local.ktv

import android.content.Context
import android.util.Log

/**
 * 本地日志实现（家用纯净版）：
 * 已移除所有远程日志上报（rz.ac19.cn）与公网 IP 探测（ipinfo.io），仅输出到本地 Logcat。
 */
object MiliLog {
    private const val TAG = "KtvLog"

    fun init(@Suppress("UNUSED_PARAMETER") context: Context) {
        // 纯净版不启动远程上报线程，不请求外部 IP 服务。
    }

    fun updateDeviceContext(
        @Suppress("UNUSED_PARAMETER") ip: String? = null,
        @Suppress("UNUSED_PARAMETER") deviceId: String? = null,
    ) {
        // no-op
    }

    fun info(msg: String) {
        Log.i(TAG, msg)
    }

    fun notice(msg: String) {
        Log.i(TAG, msg)
    }

    fun warn(msg: String) {
        Log.w(TAG, msg)
    }

    fun error(msg: String) {
        Log.e(TAG, msg)
    }

    fun awaitServerIp(@Suppress("UNUSED_PARAMETER") timeoutMs: Long = 3000L): String = ""

    fun shutdown() {
        // no-op
    }
}
