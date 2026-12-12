package io.legado.app.model.webBook

import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.entities.SearchBook
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.book.addType
import io.legado.app.help.book.removeAllBookType
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.help.http.StrResponse
import io.legado.app.help.source.getBookType
import io.legado.app.model.Debug
import io.legado.app.model.analyzeRule.AnalyzeRule
import io.legado.app.model.analyzeRule.AnalyzeRule.Companion.setCoroutineContext
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.RuleData
import io.legado.app.ui.main.explore.ExploreAdapter.Companion.exploreInfoMapList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlin.coroutines.CoroutineContext

/**
 * 网络书籍数据获取的统一入口单例（门面类）
 *
 * 负责协调书源规则解析与网络请求，涵盖：搜索、发现、书籍详情、章节目录、章节正文及精准搜书。
 * 每个核心业务均提供两套 API：
 * 1. 普通函数（如 [searchBook]、[getBookInfo]）：内部通过 [Coroutine.async] 异步启动任务，
 *    返回自定义的链式协程对象 [Coroutine]，方便在 ViewModel/UI 层使用 `.onSuccess` / `.onError` 回调。
 * 2. 挂起函数（如 [searchBookAwait]、[getBookInfoAwait]）：直接运行在调用方的协程上下文中，
 *    适合在已有协程或批量顺序流程中直接 `await` 获取结果。
 */
@Suppress("MemberVisibilityCanBePrivate")
object WebBook {

    /**
     * 异步搜索书籍（[searchBookAwait] 的 [Coroutine] 回调封装）
     *
     * @param scope 协程作用域，用于控制任务的生命周期（如 `viewModelScope`）
     * @param bookSource 执行搜索的书源配置
     * @param key 搜索关键词（书名或作者）
     * @param page 搜索页码，默认为第 1 页
     * @param context 执行网络请求与解析的协程调度器，默认为 [Dispatchers.IO]
     * @param start 协程启动模式，默认为立即启动 [CoroutineStart.DEFAULT]
     * @param executeContext 成功/失败回调执行所在的调度器，默认为主线程 [Dispatchers.Main]
     * @return 封装了搜索结果列表 `ArrayList<SearchBook>` 的链式 [Coroutine] 对象
     */
    fun searchBook(
        scope: CoroutineScope,
        bookSource: BookSource,
        key: String,
        page: Int? = 1,
        context: CoroutineContext = Dispatchers.IO,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        executeContext: CoroutineContext = Dispatchers.Main,
    ): Coroutine<ArrayList<SearchBook>> {
        return Coroutine.async(scope, context, start = start, executeContext = executeContext) {
            searchBookAwait(bookSource, key, page)
        }
    }

    /**
     * 挂起执行书籍搜索并解析结果列表
     *
     * @param bookSource 执行搜索的书源配置
     * @param key 搜索关键词
     * @param page 搜索页码，默认为 1
     * @param filter 可选的结果过滤回调（参数为：书名、作者、分类），返回 `true` 表示保留该结果
     * @param shouldBreak 可选的提前终止解析回调（参数为当前已解析到的数量），返回 `true` 时停止继续解析后续条目（常用于精准搜书）
     * @return 解析得到的搜索书籍列表 [ArrayList]<[SearchBook]>
     * @throws NoStackTraceException 当书源未配置 `searchUrl` 时抛出
     */
    suspend fun searchBookAwait(
        bookSource: BookSource,
        key: String,
        page: Int? = 1,
        filter: ((name: String, author: String, kind: String?) -> Boolean)? = null,
        shouldBreak: ((size: Int) -> Boolean)? = null
    ): ArrayList<SearchBook> {
        val searchUrl = bookSource.searchUrl
        if (searchUrl.isNullOrBlank()) {
            throw NoStackTraceException("搜索url不能为空")
        }
        // 用于在整次搜索请求与列表规则解析之间共享自定义变量
        val ruleData = RuleData()
        val analyzeUrl = AnalyzeUrl(
            mUrl = searchUrl,
            key = key,
            page = page,
            baseUrl = bookSource.bookSourceUrl,
            source = bookSource,
            ruleData = ruleData,
            coroutineContext = currentCoroutineContext()
        )
        val checkJs = bookSource.loginCheckJs
        // 发起网络请求，并在配置了 loginCheckJs 时执行登录状态检测/拦截处理
        val res = kotlin.runCatching {
            analyzeUrl.getStrResponseAwait().let {
                if (!checkJs.isNullOrBlank()) { // 检测书源是否已登录，允许 JS 修改或重新发起响应
                    analyzeUrl.evalJS(checkJs, it) as StrResponse
                } else {
                    it
                }
            }
        }.getOrElse { throwable ->
            // 请求阶段抛出异常时，若配置了 loginCheckJs，则构造一个状态码为 500 的错误响应交给 JS 尝试处理
            if (!checkJs.isNullOrBlank()) {
                val errResponse = analyzeUrl.getErrStrResponse(throwable)
                try {
                    (analyzeUrl.evalJS(checkJs, errResponse) as StrResponse).also {
                        // 如果 JS 返回的仍然是默认的 500 错误响应，说明未能恢复，继续向上抛出原异常
                        if (it.code() == 500) {
                            throw throwable
                        }
                    }
                } catch (_: Throwable) {
                    throw throwable
                }
            } else {
                throw throwable
            }
        }
        // 若发生了 HTTP 重定向，记录调试日志便于书源调试
        checkRedirect(bookSource, res)
        return BookList.analyzeBookList(
            bookSource = bookSource,
            ruleData = ruleData,
            analyzeUrl = analyzeUrl,
            baseUrl = res.url,
            body = res.body,
            isSearch = true,
            isRedirect = res.raw.priorResponse?.isRedirect == true,
            filter = filter,
            shouldBreak = shouldBreak
        )
    }

    /**
     * 异步获取发现（分类推荐）书籍列表（[exploreBookAwait] 的 [Coroutine] 回调封装）
     *
     * @param scope 协程作用域
     * @param bookSource 书源配置
     * @param url 发现分类对应的请求 URL（支持书源规则语法）
     * @param page 分页页码，默认为 1
     * @param context 执行任务的协程调度器，默认为 [Dispatchers.IO]
     * @return 封装了发现页书籍列表 `List<SearchBook>` 的链式 [Coroutine] 对象
     */
    fun exploreBook(
        scope: CoroutineScope,
        bookSource: BookSource,
        url: String,
        page: Int? = 1,
        context: CoroutineContext = Dispatchers.IO,
    ): Coroutine<List<SearchBook>> {
        return Coroutine.async(scope, context) {
            exploreBookAwait(bookSource, url, page)
        }
    }

    /**
     * 挂起执行发现页请求并解析书籍列表
     *
     * @param bookSource 书源配置
     * @param url 发现分类的 URL
     * @param page 分页页码，默认为 1
     * @return 解析得到的书籍列表 [ArrayList]<[SearchBook]>
     */
    suspend fun exploreBookAwait(
        bookSource: BookSource,
        url: String,
        page: Int? = 1,
    ): ArrayList<SearchBook> {
        val ruleData = RuleData()
        val sourceUrl = bookSource.bookSourceUrl
        // 获取发现页缓存的附加信息映射（如登录/变量上下文等）
        val exploreInfoMap = exploreInfoMapList[sourceUrl]
        val analyzeUrl = AnalyzeUrl(
            mUrl = url,
            page = page,
            baseUrl = sourceUrl,
            source = bookSource,
            ruleData = ruleData,
            coroutineContext = currentCoroutineContext(),
            infoMap = exploreInfoMap
        )
        val checkJs = bookSource.loginCheckJs
        // 发起请求并执行 loginCheckJs 登录检测逻辑
        val res = kotlin.runCatching {
            analyzeUrl.getStrResponseAwait().let {
                if (!checkJs.isNullOrBlank()) { // 检测书源是否已登录
                    analyzeUrl.evalJS(checkJs, it) as StrResponse
                } else {
                    it
                }
            }
        }.getOrElse { throwable ->
            if (!checkJs.isNullOrBlank()) {
                val errResponse = analyzeUrl.getErrStrResponse(throwable)
                try {
                    (analyzeUrl.evalJS(checkJs, errResponse) as StrResponse).also {
                        if (it.code() == 500) {
                            throw throwable
                        }
                    }
                } catch (_: Throwable) {
                    throw throwable
                }
            } else {
                throw throwable
            }
        }
        checkRedirect(bookSource, res)
        return BookList.analyzeBookList(
            bookSource = bookSource,
            ruleData = ruleData,
            analyzeUrl = analyzeUrl,
            baseUrl = res.url,
            body = res.body,
            isSearch = false
        )
    }

    /**
     * 异步获取书籍详情信息（[getBookInfoAwait] 的 [Coroutine] 回调封装）
     *
     * @param scope 协程作用域
     * @param bookSource 书源配置
     * @param book 待补充/更新详情的书籍对象
     * @param context 执行任务的协程调度器，默认为 [Dispatchers.IO]
     * @param canReName 是否允许根据详情页规则覆盖书籍名称与作者，默认为 `true`
     * @return 封装了更新后 [Book] 对象的链式 [Coroutine] 对象
     */
    fun getBookInfo(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        context: CoroutineContext = Dispatchers.IO,
        canReName: Boolean = true,
    ): Coroutine<Book> {
        return Coroutine.async(scope, context) {
            getBookInfoAwait(bookSource, book, canReName)
        }
    }

    /**
     * 挂起获取并解析书籍详情信息（书名、作者、简介、封面、目录地址等）
     *
     * @param bookSource 书源配置
     * @param book 书籍对象，解析结果会直接写回该对象中
     * @param canReName 是否允许覆盖已有的书名和作者（还受书源 `ruleBookInfo.canReName` 规则控制）
     * @return 解析填充完详情字段后的 [Book] 对象
     */
    suspend fun getBookInfoAwait(
        bookSource: BookSource,
        book: Book,
        canReName: Boolean = true,
    ): Book {
        // 先清空旧的书籍媒体类型标记，再根据当前书源类型（文本/音频/图片/视频）重新写入
        book.removeAllBookType()
        book.addType(bookSource.getBookType())
        // 若搜索阶段命中 bookUrlPattern 直接跳转到了详情页，会预先把页面源码缓存在 book.infoHtml，此处可直接复用
        if (!book.infoHtml.isNullOrEmpty()) {
            BookInfo.analyzeBookInfo(
                bookSource = bookSource,
                book = book,
                baseUrl = book.bookUrl,
                redirectUrl = book.bookUrl,
                body = book.infoHtml,
                canReName = canReName
            )
        } else {
            val analyzeUrl = AnalyzeUrl(
                mUrl = book.bookUrl,
                baseUrl = bookSource.bookSourceUrl,
                source = bookSource,
                ruleData = book,
                coroutineContext = currentCoroutineContext()
            )
            val checkJs = bookSource.loginCheckJs
            // 发起详情页请求并执行 loginCheckJs 登录检测逻辑
            val res = kotlin.runCatching {
                analyzeUrl.getStrResponseAwait().let {
                    if (!checkJs.isNullOrBlank()) { // 检测书源是否已登录
                        analyzeUrl.evalJS(checkJs, it) as StrResponse
                    } else {
                        it
                    }
                }
            }.getOrElse { throwable ->
                if (!checkJs.isNullOrBlank()) {
                    val errResponse = analyzeUrl.getErrStrResponse(throwable)
                    try {
                        (analyzeUrl.evalJS(checkJs, errResponse) as StrResponse).also {
                            if (it.code() == 500) {
                                throw throwable
                            }
                        }
                    } catch (_: Throwable) {
                        throw throwable
                    }
                } else {
                    throw throwable
                }
            }
            checkRedirect(bookSource, res)
            BookInfo.analyzeBookInfo(
                bookSource = bookSource,
                book = book,
                baseUrl = book.bookUrl,
                redirectUrl = res.url,
                body = res.body,
                canReName = canReName
            )
        }
        return book
    }

    /**
     * 异步获取章节目录列表（[getChapterListAwait] 的 [Coroutine] 回调封装）
     *
     * @param scope 协程作用域
     * @param bookSource 书源配置
     * @param book 书籍对象
     * @param runPerJs 是否在解析目录前先执行目录规则中的 `preUpdateJs`（注意形参历史拼写为 `runPerJs`）
     * @param context 执行任务的协程调度器，默认为 [Dispatchers.IO]
     * @param isFromBookInfo 是否刚从详情页流程进入，用于避免 `preUpdateJs` 中的 `refreshTocUrl()` 重复请求详情页
     * @return 封装了章节列表 `List<BookChapter>` 的链式 [Coroutine] 对象
     */
    fun getChapterList(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        runPerJs: Boolean = false,
        context: CoroutineContext = Dispatchers.IO,
        isFromBookInfo: Boolean = false
    ): Coroutine<List<BookChapter>> {
        return Coroutine.async(scope, context) {
            getChapterListAwait(bookSource, book, runPerJs, isFromBookInfo).getOrThrow()
        }
    }

    /**
     * 执行书源目录规则中的更新前脚本（`ruleToc.preUpdateJs`）
     *
     * 常用于目录 URL 会定期变化或需要动态刷新书籍信息的书源。
     * 传入 `preUpdateJs = true` 给 [AnalyzeRule] 后，脚本内才允许调用 `reGetBook()` 和 `refreshTocUrl()`。
     *
     * @param bookSource 书源配置
     * @param book 书籍对象
     * @param isFromBookInfo 是否来自详情页，用于透传给 [AnalyzeRule] 的 `fromBookInfo` 变量以防重复加载详情页
     * @return 执行结果 [Result]<[Unit]>，失败时会记录日志并确保协程取消异常不被吞没
     */
    suspend fun runPreUpdateJs(bookSource: BookSource, book: Book, isFromBookInfo: Boolean = false): Result<Unit> {
        return kotlin.runCatching {
            val preUpdateJs = bookSource.ruleToc?.preUpdateJs
            if (!preUpdateJs.isNullOrBlank()) {
                AnalyzeRule(book, bookSource, true, isFromBookInfo)
                    .setCoroutineContext(currentCoroutineContext())
                    .evalJS(preUpdateJs)
            }
        }.onFailure {
            // 若是协程被取消导致的异常，立即重新抛出 CancellationException
            currentCoroutineContext().ensureActive()
            AppLog.put("执行preUpdateJs规则失败 书源:${bookSource.bookSourceName}", it)
        }
    }

    /**
     * 挂起获取并解析书籍章节目录列表
     *
     * @param bookSource 书源配置
     * @param book 书籍对象
     * @param runPerJs 是否在请求目录前先执行 `preUpdateJs`
     * @param isFromBookInfo 是否刚从详情页获取流程进入
     * @return 包装了章节列表的 [Result]<[List]<[BookChapter]>>
     */
    suspend fun getChapterListAwait(
        bookSource: BookSource,
        book: Book,
        runPerJs: Boolean = false,
        isFromBookInfo: Boolean = false
    ): Result<List<BookChapter>> {
        // 同步更新书籍类型标记
        book.removeAllBookType()
        book.addType(bookSource.getBookType())
        return kotlin.runCatching {
            if (runPerJs) {
                runPreUpdateJs(bookSource, book, isFromBookInfo).getOrThrow()
            }
            // 当目录页地址与详情页地址相同，且详情页解析时已缓存了 tocHtml，则直接解析缓存的 HTML 避免重复请求
            if (book.bookUrl == book.tocUrl && !book.tocHtml.isNullOrEmpty()) {
                BookChapterList.analyzeChapterList(
                    bookSource = bookSource,
                    book = book,
                    baseUrl = book.tocUrl,
                    redirectUrl = book.tocUrl,
                    body = book.tocHtml,
                    isFromBookInfo = isFromBookInfo
                )
            } else {
                val analyzeUrl = AnalyzeUrl(
                    mUrl = book.tocUrl,
                    baseUrl = book.bookUrl,
                    source = bookSource,
                    ruleData = book,
                    coroutineContext = currentCoroutineContext()
                )
                val checkJs = bookSource.loginCheckJs
                // 发起目录页请求并执行 loginCheckJs 登录检测逻辑
                val res = kotlin.runCatching {
                    analyzeUrl.getStrResponseAwait().let {
                        if (!checkJs.isNullOrBlank()) { // 检测书源是否已登录
                            analyzeUrl.evalJS(checkJs, it) as StrResponse
                        } else {
                            it
                        }
                    }
                }.getOrElse { throwable ->
                    if (!checkJs.isNullOrBlank()) {
                        val errResponse = analyzeUrl.getErrStrResponse(throwable)
                        try {
                            (analyzeUrl.evalJS(checkJs, errResponse) as StrResponse).also {
                                if (it.code() == 500) {
                                    throw throwable
                                }
                            }
                        } catch (_: Throwable) {
                            throw throwable
                        }
                    } else {
                        throw throwable
                    }
                }
                checkRedirect(bookSource, res)
                BookChapterList.analyzeChapterList(
                    bookSource = bookSource,
                    book = book,
                    baseUrl = book.tocUrl,
                    redirectUrl = res.url,
                    body = res.body,
                    isFromBookInfo = isFromBookInfo
                )
            }
        }.onFailure {
            // 保证协程取消时能够正常传播 CancellationException
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * 异步获取章节正文内容（[getContentAwait] 的 [Coroutine] 回调封装）
     *
     * @param scope 协程作用域
     * @param bookSource 书源配置
     * @param book 书籍对象
     * @param bookChapter 待获取正文的章节对象
     * @param nextChapterUrl 下一章的 URL（用于正文翻页去重，避免把下一章当作当前章的下一页）
     * @param needSave 解析完成后是否自动将正文保存到本地缓存，默认为 `true`
     * @param context 执行任务的协程调度器，默认为 [Dispatchers.IO]
     * @param start 协程启动模式，默认为 [CoroutineStart.DEFAULT]
     * @param executeContext 回调执行调度器，默认为 [Dispatchers.Main]
     * @param semaphore 可选的信号量，用于限制并发下载/加载章节数（如离线缓存时控制并发）
     * @return 封装了章节正文字符串 `String` 的链式 [Coroutine] 对象
     */
    fun getContent(
        scope: CoroutineScope,
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        nextChapterUrl: String? = null,
        needSave: Boolean = true,
        context: CoroutineContext = Dispatchers.IO,
        start: CoroutineStart = CoroutineStart.DEFAULT,
        executeContext: CoroutineContext = Dispatchers.Main,
        semaphore: Semaphore? = null,
    ): Coroutine<String> {
        return Coroutine.async(
            scope,
            context,
            start = start,
            executeContext = executeContext,
            semaphore = semaphore
        ) {
            getContentAwait(bookSource, book, bookChapter, nextChapterUrl, needSave)
        }
    }

    /**
     * 挂起获取并解析章节正文内容
     *
     * @param bookSource 书源配置
     * @param book 书籍对象
     * @param bookChapter 目标章节对象
     * @param nextChapterUrl 下一章链接，用于多页正文合并时判断是否已到达下一章边界
     * @param needSave 是否持久化保存正文到本地缓存，默认为 `true`
     * @return 解析（或直接映射）得到的章节正文内容（音频/视频源可能返回播放链接）
     */
    suspend fun getContentAwait(
        bookSource: BookSource,
        book: Book,
        bookChapter: BookChapter,
        nextChapterUrl: String? = null,
        needSave: Boolean = true
    ): String {
        val contentRule = bookSource.getContentRule()
        // 若书源未配置正文解析规则（例如部分听书、视频源的章节 URL 即是直链），直接返回章节 URL
        if (contentRule.content.isNullOrEmpty()) {
            Debug.log(bookSource.bookSourceUrl, "⇒正文规则为空,使用章节链接:${bookChapter.url}")
            return bookChapter.url
        }
        // 若当前条目是分卷标题（一级目录）且没有独立链接（以标题作为占位 URL），不走正文规则，直接返回附加信息 tag
        if (bookChapter.isVolume && bookChapter.url.startsWith(bookChapter.title)) {
            Debug.log(bookSource.bookSourceUrl, "⇒一级目录正文不解析规则")
            return bookChapter.tag ?: ""
        }
        // 若章节地址就是书籍详情/目录页地址（如单页短篇），且 tocHtml 已缓存，则直接复用源码解析
        return if (bookChapter.url == book.bookUrl && !book.tocHtml.isNullOrEmpty()) {
            BookContent.analyzeContent(
                bookSource = bookSource,
                book = book,
                bookChapter = bookChapter,
                baseUrl = bookChapter.getAbsoluteURL(),
                redirectUrl = bookChapter.getAbsoluteURL(),
                body = book.tocHtml,
                nextChapterUrl = nextChapterUrl,
                needSave = needSave
            )
        } else {
            val analyzeUrl = AnalyzeUrl(
                mUrl = bookChapter.getAbsoluteURL(),
                baseUrl = book.tocUrl,
                source = bookSource,
                ruleData = book,
                chapter = bookChapter,
                coroutineContext = currentCoroutineContext()
            )
            val checkJs = bookSource.loginCheckJs
            // 发起正文请求（支持正文规则中的 webJs 和资源嗅探 regex），并执行 loginCheckJs 登录检测
            val res = kotlin.runCatching {
                analyzeUrl.getStrResponseAwait(
                    jsStr = contentRule.webJs,
                    sourceRegex = contentRule.sourceRegex
                ).let {
                    if (!checkJs.isNullOrBlank()) { // 检测书源是否已登录
                        analyzeUrl.evalJS(checkJs, it) as StrResponse
                    } else {
                        it
                    }
                }
            }.getOrElse { throwable ->
                if (!checkJs.isNullOrBlank()) {
                    val errResponse = analyzeUrl.getErrStrResponse(throwable)
                    try {
                        (analyzeUrl.evalJS(checkJs, errResponse) as StrResponse).also {
                            if (it.code() == 500) {
                                throw throwable
                            }
                        }
                    } catch (_: Throwable) {
                        throw throwable
                    }
                } else {
                    throw throwable
                }
            }
            checkRedirect(bookSource, res)
            BookContent.analyzeContent(
                bookSource = bookSource,
                book = book,
                bookChapter = bookChapter,
                baseUrl = bookChapter.getAbsoluteURL(),
                redirectUrl = res.url,
                body = res.body,
                nextChapterUrl = nextChapterUrl,
                needSave = needSave
            )
        }
    }

    /**
     * 异步跨书源精准搜索（按书名和作者精确匹配）
     *
     * 按传入顺序依次在各书源中查找书名与作者完全一致的书籍，命中第一个即立即返回。
     *
     * @param scope 协程作用域
     * @param bookSourceParts 候选书源摘要列表（内部会加载完整 [BookSource]）
     * @param name 目标书名（精确匹配）
     * @param author 目标作者（精确匹配）
     * @param context 执行任务的协程调度器，默认为 [Dispatchers.IO]
     * @param semaphore 可选的并发控制信号量
     * @return 封装了 `Pair<Book, BookSource>`（匹配到的书籍与对应书源）的链式 [Coroutine] 对象
     * @throws NoStackTraceException 当所有候选书源均未搜到精确匹配书籍时抛出
     */
    fun preciseSearch(
        scope: CoroutineScope,
        bookSourceParts: List<BookSourcePart>,
        name: String,
        author: String,
        context: CoroutineContext = Dispatchers.IO,
        semaphore: Semaphore? = null,
    ): Coroutine<Pair<Book, BookSource>> {
        return Coroutine.async(scope, context, semaphore = semaphore) {
            for (s in bookSourceParts) {
                val source = s.getBookSource() ?: continue
                val book = preciseSearchAwait(source, name, author).getOrNull()
                if (book != null) {
                    return@async Pair(book, source)
                }
            }
            throw NoStackTraceException("没有搜索到<$name>$author")
        }
    }

    /**
     * 挂起执行单书源精准搜索（书名和作者完全一致）
     *
     * 通过向 [searchBookAwait] 传入 `filter` 和 `shouldBreak`，在找到第 1 本精确匹配的书籍后立即中止后续条目解析并转换为 [Book]。
     *
     * @param bookSource 执行搜索的书源配置
     * @param name 目标书名
     * @param author 目标作者
     * @return 包装了匹配书籍的 [Result]<[Book]>
     */
    suspend fun preciseSearchAwait(
        bookSource: BookSource,
        name: String,
        author: String,
    ): Result<Book> {
        return kotlin.runCatching {
            currentCoroutineContext().ensureActive()
            searchBookAwait(
                bookSource, name,
                filter = { fName, fAuthor, _ -> fName == name && fAuthor == author },
                shouldBreak = { it > 0 }
            ).firstOrNull()?.let { searchBook ->
                currentCoroutineContext().ensureActive()
                return@runCatching searchBook.toBook()
            }
            throw NoStackTraceException("未搜索到 $name($author) 书籍")
        }.onFailure {
            currentCoroutineContext().ensureActive()
        }
    }

    /**
     * 检测网络请求是否发生过 HTTP 重定向，并在发生时输出调试日志
     *
     * @param bookSource 当前书源（以 `bookSourceUrl` 作为日志标签）
     * @param response 网络响应封装对象 [StrResponse]
     */
    private fun checkRedirect(bookSource: BookSource, response: StrResponse) {
        response.raw.priorResponse?.let {
            if (it.isRedirect) {
                Debug.log(bookSource.bookSourceUrl, "≡检测到重定向(${it.code})")
                Debug.log(bookSource.bookSourceUrl, "┌重定向后地址")
                Debug.log(bookSource.bookSourceUrl, "└${response.url}")
            }
        }
    }

}