package io.legado.app.ui.book.read

import android.app.Application
import android.content.DialogInterface
import android.os.Bundle
import android.text.Layout
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.EditText
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.lifecycleScope
import io.legado.app.R
import io.legado.app.base.BaseDialogFragment
import io.legado.app.base.BaseViewModel
import io.legado.app.data.appDb
import io.legado.app.data.entities.BookChapter
import io.legado.app.databinding.DialogContentEditBinding
import io.legado.app.databinding.DialogEditTextBinding
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocal
import io.legado.app.help.coroutine.Coroutine
import io.legado.app.lib.dialogs.alert
import io.legado.app.lib.theme.primaryColor
import io.legado.app.model.ReadBook
import io.legado.app.model.webBook.WebBook
import io.legado.app.ui.book.read.page.entities.TextChapter
import io.legado.app.utils.applyTint
import io.legado.app.utils.sendToClip
import io.legado.app.utils.setLayout
import io.legado.app.utils.showSoftInput
import io.legado.app.utils.viewbindingdelegate.viewBinding
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 内容编辑
 */
class ContentEditDialog : BaseDialogFragment(R.layout.dialog_content_edit) {

    val binding by viewBinding(DialogContentEditBinding::bind)
    val viewModel by viewModels<ContentEditViewModel>()

    // 标记是否来自正文长按选区菜单（需要自动设置光标并弹出输入法）
    private val showSoftInputOnStart: Boolean
        get() = arguments?.getBoolean("showSoftInput") == true

    override fun onStart() {
        super.onStart()
        setLayout(1f, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog?.window?.let { window ->
            // 始终采用 ADJUST_RESIZE，避免弹出输入法后遮挡光标或将顶部工具栏顶出屏幕
            @Suppress("DEPRECATION")
            val softInputMode = if (showSoftInputOnStart) {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            } else {
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
            window.setSoftInputMode(softInputMode)
        }
    }

    override fun onFragmentCreated(view: View, savedInstanceState: Bundle?) {
        binding.toolBar.setBackgroundColor(primaryColor)
        binding.toolBar.title = ReadBook.curTextChapter?.title
        initMenu()
        binding.toolBar.setOnClickListener {
            lifecycleScope.launch {
                val book = ReadBook.book ?: return@launch
                val chapter = withContext(IO) {
                    appDb.bookChapterDao.getChapter(book.bookUrl, ReadBook.durChapterIndex)
                } ?: return@launch
                editTitle(chapter)
            }
        }
        viewModel.loadStateLiveData.observe(viewLifecycleOwner) {
            if (it) {
                binding.rlLoading.visible()
            } else {
                binding.rlLoading.gone()
            }
        }
        viewModel.initContent { text ->
            val contentView = binding.contentView
            contentView.setText(text)
            contentView.post {
                if (!isAdded) return@post
                val textLayout = contentView.layout ?: return@post
                val textChapter = ReadBook.curTextChapter
                // chapterPos 作为视口显示起点（来自选区起点或当前阅读进度）
                val startPos = arguments?.getInt("chapterPos") ?: ReadBook.durChapterPos
                // cursorChapterPos 作为光标目标位置（来自选区终点之后；未传入时与显示起点一致）
                val cursorPos = arguments?.getInt("cursorChapterPos")
                /** 起点的编辑框字符下标 */
                val scrollTargetOffset = calculateTargetOffset(text, startPos, textChapter)
                /** 光标的编辑框字符下标 */
                val cursorOffset = if (cursorPos != null) {
                    calculateTargetOffset(text, cursorPos, textChapter)
                } else {
                    scrollTargetOffset
                }
                if (showSoftInputOnStart) {
                    // 来自长按选区编辑时，先请求焦点并将光标直接放置到选中内容之后
                    contentView.requestFocus()
                    contentView.setSelection(cursorOffset)
                }
                scrollSelectionIntoView(contentView, textLayout, scrollTargetOffset, cursorOffset)
                if (showSoftInputOnStart) {
                    showKeyboardAndKeepCursorVisible(contentView, scrollTargetOffset, cursorOffset)
                }
            }
        }
    }

    /**
     * 调整编辑框滚动位置：
     * 1. 若选区高度不超过当前可视高度，将显示起点放在选区起点所在行顶部（起点与光标同时可见）；
     * 2. 若选区过大超过可视高度（含输入法弹出后高度缩小的情况），向下调整视口以保证光标处于可视区域内。
     */
    private fun scrollSelectionIntoView(
        contentView: EditText,
        textLayout: Layout,
        scrollTargetOffset: Int,
        cursorOffset: Int
    ) {
        val visibleHeight = (contentView.height - contentView.compoundPaddingTop - contentView.compoundPaddingBottom)
            .coerceAtLeast(0)
        val startLineTop = textLayout.getLineTop(textLayout.getLineForOffset(scrollTargetOffset))
        val cursorLineBottom = textLayout.getLineBottom(textLayout.getLineForOffset(cursorOffset))
        val targetScrollY = computeSelectionScrollY(
            visibleHeight = visibleHeight,
            totalLayoutHeight = textLayout.height,
            startLineTop = startLineTop,
            cursorLineBottom = cursorLineBottom
        )
        contentView.scrollTo(0, targetScrollY)
    }

    /**
     * 调起系统输入法，并监听因输入法弹出造成的编辑框高度缩小，重新校准以确保光标不被输入法遮挡。
     */
    private fun showKeyboardAndKeepCursorVisible(
        contentView: EditText,
        scrollTargetOffset: Int,
        cursorOffset: Int
    ) {
        val layoutListener = object : View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: View,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                val oldHeight = oldBottom - oldTop
                val newHeight = bottom - top
                // 软键盘弹出触发 ADJUST_RESIZE 使编辑框高度变小时，重新校准滚动位置并注销监听
                if (oldHeight > 0 && newHeight in 1 until oldHeight) {
                    contentView.layout?.let { textLayout ->
                        scrollSelectionIntoView(contentView, textLayout, scrollTargetOffset, cursorOffset)
                    }
                    contentView.removeOnLayoutChangeListener(this)
                }
            }
        }
        contentView.addOnLayoutChangeListener(layoutListener)
        if (contentView.hasWindowFocus()) {
            requestShowIme(contentView)
        } else {
            // 若对话框窗口尚未获得焦点，等窗口聚焦后再调起输入法，避免被系统忽略
            contentView.viewTreeObserver.addOnWindowFocusChangeListener(
                object : ViewTreeObserver.OnWindowFocusChangeListener {
                    override fun onWindowFocusChanged(hasFocus: Boolean) {
                        if (hasFocus) {
                            contentView.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                            contentView.post {
                                if (!isAdded) return@post
                                requestShowIme(contentView)
                            }
                        }
                    }
                }
            )
        }
    }

    /**
     * 同时通过 InputMethodManager 与 WindowInsetsController 请求弹出软键盘，兼顾新旧 Android 版本。
     */
    private fun requestShowIme(contentView: EditText) {
        contentView.showSoftInput()
        dialog?.window?.let { window ->
            WindowCompat.getInsetsController(window, contentView)
                .show(WindowInsetsCompat.Type.ime())
        }
    }

    private fun initMenu() {
        binding.toolBar.inflateMenu(R.menu.content_edit)
        binding.toolBar.menu.applyTint(requireContext())
        binding.toolBar.setOnMenuItemClickListener {
            when (it.itemId) {
                R.id.menu_save -> {
                    save()
                    dismiss()
                }
                R.id.menu_reset -> viewModel.initContent(true) { content ->
                    binding.contentView.setText(content)
                    ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
                }
                R.id.menu_copy_all -> requireContext()
                    .sendToClip("${binding.toolBar.title}\n${binding.contentView.text}")
            }
            return@setOnMenuItemClickListener true
        }
    }

    private fun editTitle(chapter: BookChapter) {
        alert {
            setTitle(R.string.edit)
            val alertBinding = DialogEditTextBinding.inflate(layoutInflater)
            alertBinding.editView.setText(chapter.title)
            setCustomView(alertBinding.root)
            okButton {
                val newTitle = alertBinding.editView.text.toString()
                if (newTitle == chapter.title) return@okButton
                lifecycleScope.launch {
                    val book = ReadBook.book ?: return@launch
                    //cache 文件重命名为新的章节名
                    BookHelp.renameChapterCache(book, chapter, newTitle)
                    withContext(IO) {
                        chapter.update()
                    }
                    binding.toolBar.title = chapter.getDisplayTitle()
                    ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
                }
            }
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        save()
    }

    private fun save() {
        val content = binding.contentView.text?.toString() ?: return
        Coroutine.async {
            val book = ReadBook.book ?: return@async
            val chapter = appDb.bookChapterDao
                .getChapter(book.bookUrl, ReadBook.durChapterIndex)
                ?: return@async
            BookHelp.saveText(book, chapter, content)
            ReadBook.loadContent(ReadBook.durChapterIndex, resetPageOffset = false)
        }
    }

    class ContentEditViewModel(application: Application) : BaseViewModel(application) {
        val loadStateLiveData = MutableLiveData<Boolean>()
        var content: String? = null

        fun initContent(reset: Boolean = false, success: (String) -> Unit) {
            execute {
                val book = ReadBook.book ?: return@execute null
                val chapter = appDb.bookChapterDao
                    .getChapter(book.bookUrl, ReadBook.durChapterIndex)
                    ?: return@execute null
                if (reset) {
                    content = null
                    BookHelp.delContent(book, chapter)
                    if (!book.isLocal) ReadBook.bookSource?.let { bookSource ->
                        WebBook.getContentAwait(bookSource, book, chapter)
                    }
                }
                return@execute content ?: let {
                    val contentProcessor = ContentProcessor.get(book.name, book.origin)
                    val content = BookHelp.getContent(book, chapter) ?: return@let null
                    contentProcessor.getContent(book, chapter, content, includeTitle = false)
                        .toString()
                }
            }.onStart {
                loadStateLiveData.postValue(true)
            }.onSuccess {
                content = it
                success.invoke(it ?: "")
            }.onFinally {
                loadStateLiveData.postValue(false)
            }
        }

    }

    companion object {

        /**
         * 用于将排版层位置映射到纯正文编辑框偏移量的轻量级行信息
         * @property paragraphNum 排版层段落序号（从 1 开始，包含标题段落）
         * @property chapterPosition 该行首个字符在排版层章节文本中的起始位置
         * @property isTitle 该行是否属于章节标题
         */
        data class LineOffsetInfo(
            val paragraphNum: Int,
            val chapterPosition: Int,
            val isTitle: Boolean
        )

        /**
         * 计算编辑框的目标滚动位置 Y：
         * 1. 若选区高度不超过当前可视高度，将显示起点放在选区起点所在行顶部（起点与光标同时可见）；
         * 2. 若选区过大超过可视高度（含输入法弹出后高度缩小的情况），向下调整视口以保证光标处于可视区域内。
         */
        fun computeSelectionScrollY(
            visibleHeight: Int,
            totalLayoutHeight: Int,
            startLineTop: Int,
            cursorLineBottom: Int
        ): Int {
            val safeVisibleHeight = visibleHeight.coerceAtLeast(0)
            // 允许的最大滚动距离（文字总排版高度 - 控件实际展示高度）
            val maxScroll = maxOf(0, totalLayoutHeight - safeVisibleHeight)
            return if (safeVisibleHeight > 0 && cursorLineBottom - startLineTop > safeVisibleHeight) {
                // 选区跨度大于可视区域时，让光标所在行底部贴近可视区底边，确保光标不被遮挡或掉出显示区
                (cursorLineBottom - safeVisibleHeight).coerceIn(0, maxScroll)
            } else {
                // 选区能完整放入可视区时，保持显示起点在选区起点所在行
                minOf(startLineTop, maxScroll)
            }
        }

        /**
         * 将排版层的章节字符位置 chapterPos（含标题）换算为编辑框纯正文文本（不含章节标题）中的字符下标。
         *
         * @param text 编辑框加载的章节纯正文内容（段落间以 '\n' 分隔，不含标题）
         * @param chapterPos 排版层（含标题）的字符偏移位置
         * @param textChapter 当前章节的排版对象；为 null 时直接按原值钳制
         * @return 钳制在 0..text.length 范围内的编辑框字符下标
         */
        fun calculateTargetOffset(
            text: String,
            chapterPos: Int,
            textChapter: TextChapter?
        ): Int {
            if (text.isEmpty()) return 0
            if (textChapter == null) {
                return chapterPos.coerceIn(0, text.length)
            }
            val page = textChapter.getPageByReadPos(chapterPos)
            val targetPageLines = page?.lines?.map {
                LineOffsetInfo(it.paragraphNum, it.chapterPosition, it.isTitle)
            }.orEmpty()
            val allLines = textChapter.pages.flatMap { p ->
                p.lines.map { LineOffsetInfo(it.paragraphNum, it.chapterPosition, it.isTitle) }
            }
            return calculateTargetOffset(text, chapterPos, targetPageLines, allLines)
        }

        /**
         * 纯 Kotlin 偏移换算实现：根据当前页排版行与全章排版行，将排版层位置映射到编辑框正文字符下标。
         *
         * @param text 编辑框纯正文内容（不含标题）
         * @param chapterPos 排版层字符偏移位置
         * @param targetPageLines 目标页的排版行列表
         * @param allLines 全章的排版行列表
         */
        fun calculateTargetOffset(
            text: String,
            chapterPos: Int,
            targetPageLines: List<LineOffsetInfo>,
            allLines: List<LineOffsetInfo>
        ): Int {
            if (text.isEmpty()) return 0
            var targetOffset = chapterPos
            // 找出真正包含该位置的排版行（起始位置小于等于目标位置的最后一行）
            val textLine = targetPageLines.lastOrNull { line ->
                line.chapterPosition <= chapterPos
            } ?: targetPageLines.firstOrNull()

            if (textLine != null) {
                // 排版层段落号（包含标题）
                val pNum = textLine.paragraphNum
                // 计算排版层中属于标题的段落数（隐藏标题时为 0，正常通常为 1）
                val titlePCount = allLines
                    .filter { it.isTitle }
                    .map { it.paragraphNum }
                    .distinct()
                    .count()
                // 真正的目标正文段落号（从 1 开始）= 排版层段落号 - 标题段落数
                val targetPNum = pNum - titlePCount

                if (textLine.isTitle || targetPNum <= 0) {
                    // 编辑框内不包含章节标题，若选区位于标题行，则直接定位到正文开头
                    targetOffset = 0
                } else {
                    /** 计算段内偏移 */
                    // 在整章排版行中找出该段的第一行，进而求得段落内的相对字符偏移
                    // 必须在排版视图中求段内偏移，因为  chapterPos 是排版层的偏移。（排版和阅读视图的图片就长短不同）
                    val firstLineOfP = allLines.firstOrNull { it.paragraphNum == pNum }
                    val offsetInP = if (firstLineOfP != null) {
                        chapterPos - firstLineOfP.chapterPosition
                    } else 0

                    /** 计算段落首的偏移 */
                    var currentPNum = 1
                    var offset = 0
                    // 1. 第 1 个 \n 之后是第 2 个正文段落的起始位置，定位第 N 段需要跳过前 N-1 个 \n
                    // 2. 使用 currentPNum < targetPNum，循环结束时 offset 恰好停在目标正文段落的首字符处
                    while (currentPNum < targetPNum && offset < text.length) {
                        val nextLineBreak = text.indexOf('\n', offset)
                        if (nextLineBreak == -1) break
                        offset = nextLineBreak + 1
                        currentPNum++
                    }
                    // 注：此处按排版层段内偏移直接相加；
                    // 若同段内图片（<img>）在选区之前，或者选取跨越了段中图片，就会出错
                    // 排版层仅计 1 占位符而编辑框内为完整标签字符串
                    targetOffset = offset + maxOf(0, offsetInP)
                }
            }
            return targetOffset.coerceIn(0, text.length)
        }
    }

}