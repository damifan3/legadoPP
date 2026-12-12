package io.legado.app.service

import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseService
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppLog
import io.legado.app.constant.EventBus
import io.legado.app.constant.IntentAction
import io.legado.app.constant.NotificationId
import io.legado.app.data.appDb
import io.legado.app.help.book.update
import io.legado.app.help.config.AppConfig
import io.legado.app.model.CacheBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.cache.CacheActivity
import io.legado.app.utils.activityPendingIntent
import io.legado.app.utils.postEvent
import io.legado.app.utils.servicePendingIntent
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import splitties.init.appCtx
import splitties.systemservices.notificationManager
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * 缓存书籍服务
 */
class CacheBookService : BaseService() {

    companion object {
        var isRun = false
            private set
    }

    private val threadCount = AppConfig.threadCount
    private var cachePool =
        Executors.newFixedThreadPool(min(threadCount, AppConst.MAX_THREAD)).asCoroutineDispatcher()
    private var downloadJob: Job? = null
    // 定时刷新通知栏进度与发送 UP_DOWNLOAD 事件的协程句柄，用于在服务停止或销毁时及时取消，防止异步竞态重发通知
    private var upNotificationJob: Job? = null
    private var notificationContent = appCtx.getString(R.string.service_starting)
    private var mutex = Mutex()
    private val notificationBuilder by lazy {
        val builder = NotificationCompat.Builder(this, AppConst.channelIdDownload)
            .setSmallIcon(R.drawable.ic_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getString(R.string.offline_cache))
            .setContentIntent(activityPendingIntent<CacheActivity>("cacheActivity"))
        builder.addAction(
            R.drawable.ic_stop_black_24dp,
            getString(R.string.cancel),
            servicePendingIntent<CacheBookService>(IntentAction.stop)
        )
        builder.setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    override fun onCreate() {
        super.onCreate()
        isRun = true
        // 保存定时刷新通知协程的 Job 引用，便于在下载完成或服务销毁时显式取消
        upNotificationJob = lifecycleScope.launch {
            while (isActive) {
                delay(1000)
                notificationContent = CacheBook.downloadSummary
                upCacheBookNotification()
                postEvent(EventBus.UP_DOWNLOAD, "")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.action?.let { action ->
            when (action) {
                IntentAction.start -> addDownloadData(
                    intent.getStringExtra("bookUrl"),
                    intent.getIntExtra("start", 0),
                    intent.getIntExtra("end", 0)
                )

                //在离线缓存界面点击单本书籍的暂停按钮
                IntentAction.remove -> removeDownload(intent.getStringExtra("bookUrl"))
                // 用户点击取消按钮？
                IntentAction.stop -> {
                    AppLog.put("ZombieTask Log: CacheBookService received IntentAction.stop. Calling stopSelf()", null, false)
                    stopSelf()
                }
            }
        }
        //将服务升级为前台服务？
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onDestroy() {
        AppLog.put("ZombieTask Log: CacheBookService.onDestroy() started", null, false)
        // 1. 先标记服务已停止并取消所有后台/刷新协程，阻止后续任何通知更新调用
        isRun = false
        upNotificationJob?.cancel()
        downloadJob?.cancel()
        cachePool.close()
        CacheBook.close()// 注意这里
        // 2. 显式移除前台服务状态并撤销通知（不能仅依赖 super.onDestroy()，因为 upCacheBookNotification() 通过 notify() 更新过常驻通知，部分系统在销毁时不会自动清除）
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notificationManager.cancel(NotificationId.CacheBookService)
        super.onDestroy()// 系统销毁服务，撤销通知栏
        // 3. 在 lifecycleScope 随 super.onDestroy() 彻底取消后再次兜底撤销通知，防止临界竞态下刚发出的通知残留
        notificationManager.cancel(NotificationId.CacheBookService)
        postEvent(EventBus.UP_DOWNLOAD, "")
    }

    private fun addDownloadData(bookUrl: String?, start: Int, end: Int) {
        bookUrl ?: return
        execute {
            val cacheBook = CacheBook.getOrCreate(bookUrl) ?: return@execute
            val chapterCount = appDb.bookChapterDao.getChapterCount(bookUrl)
            val book = cacheBook.book
            if (chapterCount == 0) {
                //这本书是第一次加入下载，且本地数据库中还没有它的章节列表（chapterCount == 0），那么系统必须先发起一次网络请求去获取整本书的目录
                cacheBook.setLoading()
                mutex.withLock {
                    val name = book.name
                    if (book.tocUrl.isEmpty()) {
                        kotlin.runCatching {
                            WebBook.getBookInfoAwait(cacheBook.bookSource, book)
                        }.onFailure {
                            removeDownload(bookUrl)
                            val msg = "《$name》目录为空且加载详情页失败\n${it.localizedMessage}"
                            AppLog.put(msg, it, true)
                            return@execute
                        }
                    }
                    WebBook.getChapterListAwait(cacheBook.bookSource, book).onFailure {
                        if (book.totalChapterNum > 0) {
                            book.totalChapterNum = 0
                            book.update()
                        }
                        removeDownload(bookUrl)
                        val msg = "《$name》目录为空且加载目录失败\n${it.localizedMessage}"
                        AppLog.put(msg, it, true)
                        return@execute
                    }.getOrNull()?.let { toc ->
                        appDb.bookChapterDao.insert(*toc.toTypedArray())
                    }
                    book.update()
                }
            }
            val end2 = if (end < 0) {
                book.lastChapterIndex
            } else {
                min(end, book.lastChapterIndex)
            }
            cacheBook.addDownload(start, end2)
            notificationContent = CacheBook.downloadSummary
            upCacheBookNotification()
        }.onFinally {
            if (downloadJob == null) {
                download()
            }
        }
    }

    private fun removeDownload(bookUrl: String?) {
        CacheBook.cacheBookMap[bookUrl]?.stop()
        postEvent(EventBus.UP_DOWNLOAD, "")
        /*移除当前书籍后，如果后台调度协程处于空闲态（downloadJob == null），
        通过调用 download() 继续下载队列中剩余的其他书籍能够；
        若已无剩余书籍，则借由其生命周期出口安全触发 stopSelf() 销毁服务。
        */
        if (downloadJob == null && CacheBook.isRun) {
            download()
            return
        }
        if (CacheBook.cacheBookMap.isEmpty()) {
            stopSelf()
        }
    }

    private fun download() {
        downloadJob?.cancel()
        downloadJob = lifecycleScope.launch(cachePool) {
            CacheBook.startProcessJob(cachePool)
            // 所有缓存任务完成后，先取消每秒刷新通知的协程再调用 stopSelf()，缩小多线程切换期间的竞态窗口
            upNotificationJob?.cancel()
            stopSelf()
        }
    }

    private fun upCacheBookNotification() {
        // 服务已停止或正在销毁时禁止再通过 notify() 发送常驻通知，避免制造无法划掉的僵尸通知
        if (!isRun) return
        notificationBuilder.setContentText(notificationContent)
        val notification = notificationBuilder.build()
        notificationManager.notify(NotificationId.CacheBookService, notification)
    }

    /**
     * 更新通知
     * super.onStartCommand 内部会调用重写后的这个，是多态
     */
    override fun startForegroundNotification() {
        notificationBuilder.setContentText(notificationContent)
        val notification = notificationBuilder.build()
        try {
        startForeground(NotificationId.CacheBookService, notification)
            io.legado.app.constant.AppLog.put("ZombieTask Log: CacheBookService.startForeground() success", null, false)
        } catch (e: Exception) {
            io.legado.app.constant.AppLog.put("ZombieTask Log: CacheBookService.startForeground() failed (ForegroundServiceStartNotAllowedException?)", e, false)
            throw e
        }
    }

}