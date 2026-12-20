/**
 * 定时任务智能缓存规划器与状态存储
 *
 * 文件位置：app/src/main/java/io/legado/app/model/AutoTaskCachePlanner.kt
 *
 * 核心职责：
 * 1. 维护每本书独立的定时任务扫描水位线（watermark）、延迟解锁池（pendingUrls）
 *    与异步落盘确认池（verifyingUrls），避免与书架手动刷新目录互相干扰。
 * 2. 解析章节 tag 中的发布时间戳，结合 isVip / isPay 状态判定某章当前是否可缓存。
 * 3. 在停跑多天（例如 15 天 / 1 个月）或期间手动刷新过目录后，仍能准确找出所有
 *    未缓存且已满足可读条件的章节进行补下载，同时不回溯重下历史老章节。
 *
 * 说明：规划器本身（AutoTaskCachePlanner）为纯 Kotlin 实现，不依赖 Android Context 或 Room，
 * 便于直接编写 JVM 单元测试覆盖所有边界条件；状态持久化由同文件的 AutoTaskCacheStateStore 封装。
 */
package io.legado.app.model

import io.legado.app.data.entities.BookChapter
import io.legado.app.help.CacheManager
import io.legado.app.utils.GSON
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.fromJsonObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 定时任务独立水位线锚点。
 *
 * @property url 水位线所在章节的唯一 URL（主定位依据）
 * @property index 水位线所在章节的目录序号（URL 失效时的兜底定位依据）
 * @property timestampMs 水位线章节的发布时间戳毫秒值（URL 失效时的优先降级定位依据）
 */
data class AutoTaskCacheWatermark(
    val url: String = "",
    val index: Int = -1,
    val timestampMs: Long? = null
)

/**
 * 单本书的智能缓存追踪状态。
 *
 * @property watermark 上次定时任务处理到的目录末尾锚点；首次启用时为 null
 * @property pendingUrls 暂不可读（VIP 且未购；开启时间解锁时且未满指定小时数）而延迟等待的章节 URL 集合（不计重试次数）
 * @property verifyingUrls 已派发给 CacheBook 但尚未在下一次任务中确认本地落盘的章节映射（URL -> 已派发次数）
 */
data class AutoTaskCacheState(
    val watermark: AutoTaskCacheWatermark? = null,
    val pendingUrls: LinkedHashSet<String> = linkedSetOf(),
    val verifyingUrls: LinkedHashMap<String, Int> = linkedMapOf()
)

/**
 * 智能缓存追踪状态持久化工具。
 *
 * 复用阅读现有的 [CacheManager]（底层为 Room 的 `caches` 键值表），
 * 传入 `saveTime = 0`（对应 `deadline = 0L`）使其永不过期，无需改动数据库表结构或编写迁移脚本。
 */
object AutoTaskCacheStateStore {

    // caches 表 key 前缀，按书籍 URL 的 16 位 MD5 做隔离，避免与书源变量等已有前缀冲突
    private const val KEY_PREFIX = "auto_task_cache_state:"

    /**
     * 生成指定书籍在 caches 表中的唯一键名。
     *
     * @param bookUrl 书籍 URL
     * @return 带有独立命名空间前缀的存储键
     */
    fun buildKey(bookUrl: String): String {
        return KEY_PREFIX + MD5Utils.md5Encode16(bookUrl)
    }

    /**
     * 读取指定书籍的智能缓存追踪状态。
     * 若尚未保存或反序列化异常，则安全返回空初始状态，并确保集合字段非空。
     *
     * @param bookUrl 书籍 URL
     * @return 该书籍当前的追踪状态
     */
    fun load(bookUrl: String): AutoTaskCacheState {
        val rawJson = CacheManager.get(buildKey(bookUrl)) ?: return AutoTaskCacheState()
        val parsed = GSON.fromJsonObject<AutoTaskCacheState>(rawJson).getOrNull()
            ?: return AutoTaskCacheState()
        // 防御性拷贝：避免 Gson 反序列化缺失字段时通过反射写入 null 集合引发运行时 NPE
        val rawPending: Collection<String>? = parsed.pendingUrls
        val safePendingUrls = LinkedHashSet<String>()
        rawPending?.forEach { url ->
            if (url.isNotBlank()) safePendingUrls.add(url)
        }
        val rawVerifying: Map<String, Int>? = parsed.verifyingUrls
        val safeVerifyingUrls = LinkedHashMap<String, Int>()
        rawVerifying?.forEach { (url, count) ->
            if (url.isNotBlank() && count > 0) {
                safeVerifyingUrls[url] = count
            }
        }
        return AutoTaskCacheState(
            watermark = parsed.watermark,
            pendingUrls = safePendingUrls,
            verifyingUrls = safeVerifyingUrls
        )
    }

    /**
     * 持久化指定书籍的智能缓存追踪状态（永不过期）。
     *
     * @param bookUrl 书籍 URL
     * @param state 需要保存的最新追踪状态
     */
    fun save(bookUrl: String, state: AutoTaskCacheState) {
        val json = GSON.toJson(state)
        CacheManager.put(buildKey(bookUrl), json, saveTime = 0)
    }

    /**
     * 清除指定书籍的智能缓存追踪状态。
     *
     * @param bookUrl 书籍 URL
     */
    fun clear(bookUrl: String) {
        CacheManager.delete(buildKey(bookUrl))
    }
}

/**
 * 定时任务智能缓存核心规划器。
 *
 * 作用：根据最新目录、独立水位线、延迟解锁池与本地缓存状态，
 * 计算本次应当派发给 CacheBook 的章节列表以及需要持久化保存的新状态。
 */
object AutoTaskCachePlanner {

    // 默认最小等待小时数（48 小时即两天）
    const val DEFAULT_MIN_AGE_HOURS = 48

    // 可读章节异步派发后，若连续这么多次检查仍未在本地看到缓存文件，则放弃自动重试，防止死章无限请求
    const val DEFAULT_MAX_VERIFY_RETRIES = 3

    // 一小时对应的毫秒数
    private const val ONE_HOUR_MS = 3_600_000L

    // 匹配章节信息中的日期时间字符串（兼容 `yyyy-MM-dd HH:mm:ss`、`yyyy-MM-dd HH:mm`、`yyyy-MM-dd` 及 `/` 分隔符）
    private val dateTimeSecondsRegex = Regex("""(\d{4}[-/]\d{1,2}[-/]\d{1,2}\s+\d{1,2}:\d{2}:\d{2})""")
    private val dateTimeMinutesRegex = Regex("""(\d{4}[-/]\d{1,2}[-/]\d{1,2}\s+\d{1,2}:\d{2})""")
    private val dateOnlyRegex = Regex("""(\d{4}[-/]\d{1,2}[-/]\d{1,2})""")

    /**
     * 规划结果封装。
     *
     * @property chaptersToCache 本次需要派发给 CacheBook 下载的章节列表（按目录顺序排列，已排除分卷）
     * @property nextState 计算后的最新追踪状态，需由调用方写回持久化存储
     */
    data class PlanResult(
        val chaptersToCache: List<BookChapter>,
        val nextState: AutoTaskCacheState
    )

    /**
     * 计算本次定时任务应该缓存的章节及更新后的追踪状态。
     *
     * 候选章节集合组成（不依赖固定“最近 N 天”窗口，停跑多久都不会漏）：
     * 1. 若尚未建立水位线（首次启用）：以本次刷新新增的章节（`url !in beforeUrls`）为候选，不回溯历史老章节；
     * 2. 若已建立水位线：纳入以下四类章节的并集：
     *    - 目录中位于水位线之后的全部章节（即使期间在书架手动刷新过目录也能找回）；
     *    - 上次暂不可读、仍在 `previousState.pendingUrls` 中的章节；
     *    - 上次已派发但尚未确认落盘、仍在 `previousState.verifyingUrls` 中的章节；
     *    - 本次新出现的任意章节（`url !in beforeUrls`，兜底极少见的在水位线之前插章场景）。
     *
     * @param afterList 本次刷新（及可选自动购买二次刷新）后的最新完整目录
     * @param beforeUrls 本次刷新前本地数据库已有的章节 URL 集合
     * @param previousState 上一次保存的追踪状态
     * @param hasLocalContent 本地是否已存在该章节缓存文件的判定函数
     * @param minAgeHours 未购 VIP 章节需要等待的最小小时数，默认 48 小时（仅在 `unlockByAge = true` 时生效）
     * @param maxVerifyRetries 可读章节派发后的最大重试确认次数，默认 3 次
     * @param nowMs 当前时间戳（毫秒），默认取系统时间；支持注入以方便单元测试
     * @param unlockByAge 是否启用“超过指定小时数后视为解锁”的时间放行规则；设为 `false` 时仅放行免费/共享或已购章节
     * @return 本次待缓存章节列表与最新追踪状态（当前待解锁数量可直接取 `nextState.pendingUrls.size`）
     */
    fun plan(
        afterList: List<BookChapter>,
        beforeUrls: Set<String>,
        previousState: AutoTaskCacheState,
        hasLocalContent: (BookChapter) -> Boolean,
        minAgeHours: Int = DEFAULT_MIN_AGE_HOURS,
        maxVerifyRetries: Int = DEFAULT_MAX_VERIFY_RETRIES,
        nowMs: Long = System.currentTimeMillis(),
        unlockByAge: Boolean = true
    ): PlanResult {
        val safeMinAgeHours = minAgeHours.coerceAtLeast(0)
        val safeMaxRetries = maxVerifyRetries.coerceAtLeast(1)

        val previousWatermark = previousState.watermark
        val previousPending = previousState.pendingUrls
        val previousVerifying = previousState.verifyingUrls

        // 若已有水位线，先计算目录中“水位线之后”的起始下标；否则置为 afterList.size，仅看 beforeUrls 之外的新增章
        val afterWatermarkStartPos = if (previousWatermark != null) {
            resolveStartIndexAfterWatermark(afterList, previousWatermark)
        } else {
            afterList.size
        }

        /** 存放要下载的章节 */
        val chaptersToCache = ArrayList<BookChapter>()
        val nextPendingUrls = LinkedHashSet<String>()

        val nextVerifyingUrls = LinkedHashMap<String, Int>()

        // 按目录顺序遍历一次，既避免重复章节，也保证最终派发队列有序
        afterList.forEachIndexed { listPos, chapter ->
            // 分卷标题没有正文内容，直接跳过
            if (chapter.isVolume) return@forEachIndexed

            val chapterUrl = chapter.url
            /** 在独立水位线之后 */
            val isAfterWatermark = listPos >= afterWatermarkStartPos
            /** 在延迟解锁池里 */
            val isInPending = chapterUrl in previousPending
            /** 在异步落盘确认池里 */
            val isInVerifying = chapterUrl in previousVerifying
            /** 本次刷新前数据库里没有的新 URL */
            val isNewByDbDiff = chapterUrl !in beforeUrls

            // 不属于任何候选来源的历史老章节直接忽略，避免误下载已清理缓存的旧章节
            // 反向过滤：只有满足下面 4 个条件中的任意 1 个，章节才会进入后续的“查本地缓存 → 判定是否可读 → 派发下载 / 放入延迟池”流程：
            if (!isAfterWatermark && !isInPending && !isInVerifying && !isNewByDbDiff) {
                return@forEachIndexed
            }

            // 如果本地已经存在缓存文件，说明已下载完成（或用户已手动看过），直接移出等待池与确认池
            if (hasLocalContent(chapter)) {
                return@forEachIndexed
            }

            if (isChapterCacheable(chapter, safeMinAgeHours, nowMs, unlockByAge)) {
                // 已满足可读条件：检查此前是否已连续派发过多次仍未落盘
                //如果章节在 previousVerifying 中，取值；如果不在，则之前没尝试过下载，置0
                val previousAttempts = previousVerifying[chapterUrl] ?: 0
                if (previousAttempts < safeMaxRetries) {
                    chaptersToCache.add(chapter)
                    nextVerifyingUrls[chapterUrl] = previousAttempts + 1
                }
                // 若 previousAttempts >= safeMaxRetries，则不再加入 nextVerifyingUrls，停止无限重试
            } else {
                // 暂不可读（未购 VIP 且未满足时间解锁条件，或已关闭按时间自动解锁）：不下载、不计重试次数，留在延迟解锁池等待后续补缓存
                nextPendingUrls.add(chapterUrl)
            }
        }

        // 推进水位线到最新目录的最后一个非分卷章节；若目录为空则沿用旧水位线
        val lastAnchorChapter = afterList.lastOrNull { !it.isVolume } ?: afterList.lastOrNull()
        val nextWatermark = if (lastAnchorChapter != null) {
            AutoTaskCacheWatermark(
                url = lastAnchorChapter.url,
                index = lastAnchorChapter.index,
                timestampMs = parseChapterTimestampMs(lastAnchorChapter.tag)
            )
        } else {
            previousWatermark
        }

        return PlanResult(
            chaptersToCache = chaptersToCache,
            nextState = AutoTaskCacheState(
                watermark = nextWatermark,
                pendingUrls = nextPendingUrls,
                verifyingUrls = nextVerifyingUrls
            )
        )
    }

    /**
     * 判定单个章节在当前时刻是否可以安全缓存（不会缓存到未解锁提示语）。
     *
     * 判定规则（按优先级从高到低）：
     * 1. `!chapter.isVip`：免费章节，或书源已标记为共享（如起点知秋源将 🍎 共享章设为 isVip = false）→ 可缓存；
     * 2. `chapter.isPay`：用户账号已购买（🔑）或刚通过自动购买解锁 → 可缓存；
     * 3. 若 `!unlockByAge`（已关闭“按时间自动解锁”）：其余未购 VIP 章节一律拦截等待，不解析 `tag` 时间戳；
     * 4. 若 `unlockByAge == true`：
     *    - 若 `minAgeHours <= 0`：不额外等待，直接放行；
     *    - 解析 `chapter.tag` 中的发布时间戳：
     *      - 若无法解析出时间戳：为兼容老旧无时间书源，避免永久卡死在延迟池，按可缓存处理；
     *      - 若已距今达到或超过 `minAgeHours` 小时 → 可缓存；
     *      - 否则（仍在限制时间内）→ 暂不可缓存。
     *
     * @param chapter 待判定的章节对象
     * @param minAgeHours 未购 VIP 章节的最小等待小时数（仅在 `unlockByAge = true` 时生效）
     * @param nowMs 当前时间戳（毫秒）
     * @param unlockByAge 是否允许超过 `minAgeHours` 小时后自动视为已解锁，默认为 `true`
     * @return true 表示当前可安全缓存，false 表示应延迟等待
     */
    fun isChapterCacheable(
        chapter: BookChapter,
        minAgeHours: Int = DEFAULT_MIN_AGE_HOURS,
        nowMs: Long = System.currentTimeMillis(),
        unlockByAge: Boolean = true
    ): Boolean {
        // 1. 免费/已共享（!isVip）或已购买（isPay）章节，始终可安全缓存
        if (!chapter.isVip || chapter.isPay) {
            return true
        }
        // 2. 关闭“按时间自动解锁”后，未购 VIP 章节一律等待（即使无时间戳或 minAgeHours <= 0 也不放行）
        if (!unlockByAge) {
            return false
        }
        // 3. 开启时间解锁且等待小时数 <= 0 时，保持原语义：不额外等待直接放行
        if (minAgeHours <= 0) {
            return true
        }
        val publishTimeMs = parseChapterTimestampMs(chapter.tag) ?: return true
        val elapsedMs = nowMs - publishTimeMs
        val requiredMs = minAgeHours.toLong() * ONE_HOUR_MS
        return elapsedMs >= requiredMs
    }

    /**
     * 在最新目录中定位“水位线之后”的起始列表下标（0-based）。
     *
     * 定位优先级：
     * 1. 主路径：按 `watermark.url` 精确匹配，返回命中位置的下一项；
     * 2. 降级一（原锚点章节被删除或改链）：若有 `watermark.timestampMs`，
     *    查找第一个非分卷且发布时间严格晚于 `watermark.timestampMs` 的章节；
     * 3. 降级二（无时间戳可用，或剩余章节时间均不晚于水位线）：
     *    使用 `watermark.index + 1`（按目录 `chapter.index` 定位，越界则钳制到 `[0, afterList.size]`）。
     *
     * @param afterList 最新目录列表
     * @param watermark 上次记录的水位线
     * @return 严格位于水位线之后的第一个列表下标（可能等于 `afterList.size` 表示无后续章节）
     */
    fun resolveStartIndexAfterWatermark(
        afterList: List<BookChapter>,
        watermark: AutoTaskCacheWatermark
    ): Int {
        if (afterList.isEmpty()) return 0

        // 1. 优先按 URL 精确匹配
        if (watermark.url.isNotBlank()) {
            val matchedPos = afterList.indexOfFirst { it.url == watermark.url }
            if (matchedPos >= 0) {
                return matchedPos + 1
            }
        }

        // 2. 降级按时间戳查找第一条晚于水位线时间的非分卷章节
        val watermarkTime = watermark.timestampMs
        if (watermarkTime != null) {
            val firstNewerPos = afterList.indexOfFirst { chapter ->
                if (chapter.isVolume) return@indexOfFirst false
                val ts = parseChapterTimestampMs(chapter.tag) ?: return@indexOfFirst false
                ts > watermarkTime
            }
            if (firstNewerPos >= 0) {
                return firstNewerPos
            }
        }

        // 3. 最后按章节序号 index 兜底（查找第一个 index > watermark.index 的位置）
        if (watermark.index >= 0) {
            val firstGreaterIndexPos = afterList.indexOfFirst { it.index > watermark.index }
            return if (firstGreaterIndexPos >= 0) firstGreaterIndexPos else afterList.size
        }

        return afterList.size
    }

    /**
     * 从章节附加信息 `tag` 中提取并解析发布时间戳（毫秒）。
     *
     * 例如某点源生成的 `tag` 为 `"2026-12-18 20:00 | 3200字"`（开启字数统计剥离后为 `"2026-12-18 20:00 | "`）。
     * 每次调用新建 SimpleDateFormat 实例以保证多线程安全，并关闭宽松解析防止非法日期被静默进位。
     *
     * @param tag 章节 `tag` 字段（来自书源 `updateTime` 规则）
     * @return 解析成功的毫秒时间戳；无法识别时返回 null
     */
    fun parseChapterTimestampMs(tag: String?): Long? {
        if (tag.isNullOrBlank()) return null

        val matchSeconds = dateTimeSecondsRegex.find(tag)?.groupValues?.get(1)
        if (matchSeconds != null) {
            return parseWithPattern(matchSeconds.replace('/', '-'), "yyyy-MM-dd HH:mm:ss")
        }

        val matchMinutes = dateTimeMinutesRegex.find(tag)?.groupValues?.get(1)
        if (matchMinutes != null) {
            return parseWithPattern(matchMinutes.replace('/', '-'), "yyyy-MM-dd HH:mm")
        }

        val matchDate = dateOnlyRegex.find(tag)?.groupValues?.get(1)
        if (matchDate != null) {
            return parseWithPattern(matchDate.replace('/', '-'), "yyyy-MM-dd")
        }

        return null
    }

    /**
     * 使用指定格式严格解析日期字符串。
     *
     * @param text 标准化为 `-` 分隔后的日期文本
     * @param pattern SimpleDateFormat 格式模板
     * @return 毫秒时间戳；解析失败时返回 null
     */
    private fun parseWithPattern(text: String, pattern: String): Long? {
        return runCatching {
            val formatter = SimpleDateFormat(pattern, Locale.getDefault()).apply {
                isLenient = false
            }
            formatter.parse(text)?.time
        }.getOrNull()
    }
}
