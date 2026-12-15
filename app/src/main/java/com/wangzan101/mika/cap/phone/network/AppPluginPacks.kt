package com.wangzan101.mika.cap.phone.network

import android.content.Context
import java.io.File

/**
 * 应用插件包在磁盘上的位置。
 *
 * 插件包不只有抓包规则，还能带 `flows` 应用脚本。目录必须在**接上手机之前**就能读——
 * `phone_run_flow` 可能在任何时刻被调用，不能因为还没建屏就说「这个 App 没有脚本」。
 *
 * 和设置页共用同一个 store。每次进程启动后首次使用时按 version 检查内置包升级。
 */
object AppPluginPacks {

    fun roots(context: Context): List<File> = CapturePluginProfileStore.forContext(context).roots()
}
