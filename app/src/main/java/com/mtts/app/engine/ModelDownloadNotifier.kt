package com.mtts.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.mtts.app.R
import com.mtts.app.ui.MainActivity
import com.mtts.app.util.MttsLog

/**
 * 模型下载进度通知。
 *
 * ## 为什么需要
 *
 * ZipVoice 整包 178MB / 526MB，在手机网络下要下几分钟甚至十几分钟。
 * 这期间用户切到别的应用（甚至锁屏），App 的 Compose 进度条就看不见了，
 * 完全不知道是在下、卡住了、还是已经失败。系统通知栏是唯一可靠的进度出口。
 *
 * ## 设计
 *
 * - 单一通知位（固定 [NOTIF_ID]）：同时只会有一次下载，不必支持多条并存。
 * - 低打扰：`IMPORTANCE_LOW`，不出声、不弹横幅，只在通知栏静默更新。
 * - `setOnlyAlertOnce(true)`：避免每 1% 都触发一次提醒。
 * - 进度用 `setProgress(100, pct, false)`；解包阶段（pct 到 100 但还没完）
 *   切到 indeterminate，用户能看出「在解压不是卡住」。
 * - 完成/失败时改成真正的提醒（`setAutoCancel(true)` + 高优先级一次性提示）。
 *
 * 调用方（[SherpaModelDownload.install]）只需在关键节点调用本类，
 * 所有通知相关的异常都被吞掉 —— 通知失败绝不能影响下载本身。
 */
object ModelDownloadNotifier {

    private const val TAG = "DlNotif"

    private const val CHANNEL_ID = "mtts_model_download"
    private const val CHANNEL_NAME = "模型下载"

    /** 进度通知固定占用一个 id */
    private const val NOTIF_ID = 0x4D54  // "MT"

    private fun nm(ctx: Context): NotificationManager? =
        ctx.getSystemService(NotificationManager::class.java)

    /** 建通道（幂等，可反复调用） */
    private fun ensureChannel(ctx: Context, nm: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW).apply {
                    description = "下载 ZipVoice 等离线模型时的进度提示"
                    setShowBadge(false)
                    enableVibration(false)
                    setSound(null, null)
                }
            )
        } catch (t: Throwable) {
            MttsLog.w(TAG, "createChannel failed: ${t.message}")
        }
    }

    /** 点通知回到 App（下载页/设置页由 App 自己决定，这里只负责打开主界面） */
    private fun contentIntent(ctx: Context): PendingIntent? = try {
        PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    } catch (t: Throwable) {
        MttsLog.w(TAG, "contentIntent failed: ${t.message}")
        null
    }

    /**
     * 更新下载进度。
     *
     * @param label     模型名（如「ZipVoice int8 基座」）
     * @param pct       0..100；下载阶段是真实百分比
     * @param detail    次要文案，如「86 MB / 178 MB」
     * @param unpacking true = 已下完、正在解包/安装（进度条转 indeterminate）
     */
    fun progress(ctx: Context, label: String, pct: Int, detail: String, unpacking: Boolean = false) {
        val manager = nm(ctx) ?: return
        // 用户可能在系统里关掉了本渠道通知 —— 关掉就安静地不打扰，不报错
        if (!notificationsEnabled(ctx, manager)) return
        ensureChannel(ctx, manager)
        try {
            val p = pct.coerceIn(0, 100)
            val builder = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(if (unpacking) "正在安装 $label" else "正在下载 $label")
                .setContentText(detail)
                .setOngoing(true)                       // 下载中不可滑动清除
                .setOnlyAlertOnce(true)                 // 反复更新不重复提醒
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_PROGRESS)
            contentIntent(ctx)?.let { builder.setContentIntent(it) }
            if (unpacking) {
                // 解包可能几分钟没进度变化，用 indeterminate 表示「在动」
                builder.setProgress(0, 0, true)
            } else {
                builder.setProgress(100, p, false)
            }
            manager.notify(NOTIF_ID, builder.build())
        } catch (t: Throwable) {
            MttsLog.w(TAG, "progress notify failed: ${t.message}")
        }
    }

    /** 下载成功：改成可清除的完成提醒 */
    fun success(ctx: Context, label: String, message: String) {
        val manager = nm(ctx) ?: return
        if (!notificationsEnabled(ctx, manager)) return
        ensureChannel(ctx, manager)
        try {
            val builder = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("$label 已就绪")
                .setContentText(message)
                .setOngoing(false)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_STATUS)
            contentIntent(ctx)?.let { builder.setContentIntent(it) }
            manager.notify(NOTIF_ID, builder.build())
        } catch (t: Throwable) {
            MttsLog.w(TAG, "success notify failed: ${t.message}")
        }
    }

    /** 下载失败：同样可清除，但把原因写清楚，方便用户判断要不要重试 */
    fun failed(ctx: Context, label: String, reason: String) {
        val manager = nm(ctx) ?: return
        if (!notificationsEnabled(ctx, manager)) return
        ensureChannel(ctx, manager)
        try {
            val builder = Notification.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("$label 下载失败")
                .setContentText(reason)
                .setStyle(Notification.BigTextStyle().bigText(reason))
                .setOngoing(false)
                .setAutoCancel(true)
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_ERROR)
            contentIntent(ctx)?.let { builder.setContentIntent(it) }
            manager.notify(NOTIF_ID, builder.build())
        } catch (t: Throwable) {
            MttsLog.w(TAG, "failed notify failed: ${t.message}")
        }
    }

    /** 取消（用户中止 / 页面退出时清理） */
    fun cancel(ctx: Context) {
        try {
            nm(ctx)?.cancel(NOTIF_ID)
        } catch (_: Throwable) {}
    }

    /**
     * 通知是否对用户可见。
     *
     * 注意：`areNotificationsEnabled()` 只反映 App 级开关；渠道级被关的情况
     * 由系统自己过滤，这里不用细分 —— 多渠道判断徒增复杂度，且不会被用户感知。
     */
    private fun notificationsEnabled(ctx: Context, manager: NotificationManager): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            manager.areNotificationsEnabled()
        } else true
    } catch (_: Throwable) {
        true
    }
}
