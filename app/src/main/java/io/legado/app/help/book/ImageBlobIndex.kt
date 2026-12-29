package io.legado.app.help.book

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 单书作用域的图片内容寻址去重（CAS）索引管理器。
 *
 * 设计目标：
 * 1. 每本书在自己的 `images/` 目录下维护一份轻量级索引文件 `.image_index.tsv`，
 *    记录 `srcHash(16位MD5) -> blobFileName(如 blob_<内容16位MD5>.svg)` 的映射关系。
 * 2. 相同内容（无论原 URL、尾部 JSON 参数或 JS 过程是否不同）在磁盘上只存 1 份物理 blob 文件，
 *    且上层 `ImageProvider.bitmapLruCache` 使用物理文件路径作为键，因此会自动共享同一份 Bitmap。
 * 3. 纯 JVM 实现（直接接收 `imagesDir: File`，不依赖 Android Context），方便编写高质量单元测试。
 *
 * 并发与一致性设计：
 * - 第一层哈希表 [bookStates] 按书籍目录隔离，不同书籍之间完全无锁竞争；
 * - 第二层哈希表 [BookIndexState.entries] 在首次懒加载后支持 O(1) 无锁并发读取；
 * - 写入采用“先原子落盘 blob 文件，再追加索引行”的顺序；删除采用墓碑行（`srcHash\t\n`）；
 *   当追加产生的废行数达到压缩阈值时，使用 `tmp + fd.sync() + renameTo` 执行原子压缩重写。
 */
object ImageBlobIndex {

    /* 单书索引文件名（放在书籍 images/ 目录内，删书时随目录自动清空，无需跨书 GC） */
    const val INDEX_FILE_NAME = ".image_index.tsv"

    /* 压缩重写时使用的临时文件名 */
    private const val INDEX_TEMP_NAME = ".image_index.tsv.tmp"

    /* 触发索引压缩所需的最小废行数（避免小文件只有几条记录时反复全量重写） */
    private const val COMPACT_MIN_REDUNDANT = 200

    /* 合法 16 位十六进制 srcHash 校验规则（同时用于过滤断电导致的残缺末行） */
    private val srcHashRegex = Regex("^[a-fA-F0-9]{16}$")

    /* 合法去重物理文件名校验规则（防止索引损坏或异常值导致路径穿越） */
    private val blobNameRegex = Regex("^blob_[a-fA-F0-9]{16}\\.[a-zA-Z0-9]+$")

    /** 临时文件自增序号，确保多线程并发写同一 blob 时临时文件名绝对唯一且兼容 minSdk 21 */
    private val tempFileSeq = AtomicLong(0L)

    /**
     * 单本书的内存索引状态对象。
     *
     * 变量命名与含义：
     * - [lock]：单书独立重入锁，保护该书索引的懒加载、修改、追加写入与压缩重写
     * - [loaded]：懒加载完成标记，使用 @Volatile 保证多线程可见性，加载完成后 get() 可无锁直读
     * - [entries]：内存哈希表，Key 为 16 位 srcHash，Value 为去重后的 blob 文件名
     * - [redundantLines]：磁盘文件中“被覆盖的旧行 + 墓碑行”的累计数量，达到阈值时触发压缩
     */
    private class BookIndexState {
        val lock = ReentrantLock()

        @Volatile
        var loaded: Boolean = false
        val entries = ConcurrentHashMap<String, String>()
        var redundantLines: Int = 0
    }

    // 第一层哈希表：Key 为书籍 images 目录绝对路径，Value 为对应书籍的索引状态
    private val bookStates = ConcurrentHashMap<String, BookIndexState>()

    /**
     * 获取某本书对应的内存索引状态（若不存在则线程安全地创建空状态）。
     */
    private fun getState(imagesDir: File): BookIndexState {
        return bookStates.getOrPut(imagesDir.absolutePath) { BookIndexState() }
    }

    /**
     * 判断某个文件名是否符合 CAS blob 文件命名规范。
     *
     * @param fileName 待检查的文件名（不含目录路径）
     * @return true 表示形如 `blob_<16位十六进制>.<后缀>`
     */
    fun isBlobFileName(fileName: String): Boolean {
        return blobNameRegex.matches(fileName)
    }

    /**
     * 懒加载：仅在首次访问某本书的图片时顺序读取一次 `.image_index.tsv` 填充内存哈希表。
     * 采用双重检查锁（Double-Checked Locking），加载完成后后续高频 get() 无需加锁。
     */
    private fun ensureLoaded(imagesDir: File, state: BookIndexState) {
        if (state.loaded) return
        state.lock.withLock {
            if (state.loaded) return
            val indexFile = File(imagesDir, INDEX_FILE_NAME)
            if (indexFile.exists()) {
                var totalValidLines = 0
                indexFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val tabIdx = line.indexOf('\t')
                        // 跳过空行或断电导致的残缺末行
                        if (tabIdx <= 0) return@forEach
                        val srcHash = line.substring(0, tabIdx)
                        val blobFileName = line.substring(tabIdx + 1)
                        if (!srcHashRegex.matches(srcHash)) return@forEach
                        if (blobFileName.isEmpty()) {
                            // 墓碑行（右侧为空值）：表示该 srcHash 映射已被删除
                            totalValidLines++
                            state.entries.remove(srcHash)
                        } else if (blobNameRegex.matches(blobFileName)) {
                            // 正常映射行：后出现的行自动覆盖先出现的行（Last-Write-Wins）
                            totalValidLines++
                            state.entries[srcHash] = blobFileName
                        }
                        // 非法 blobFileName（如包含路径分隔符）直接忽略，防止路径穿越
                    }
                }
                // 废行数 = 合法总行数 - 当前有效映射数
                state.redundantLines = (totalValidLines - state.entries.size).coerceAtLeast(0)
            }
            state.loaded = true
        }
    }

    /**
     * O(1) 查询某个 `srcHash` 对应的去重 blob 文件名。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param srcHash 原始图片地址的 16 位 MD5
     * @return 命中的物理 blob 文件名；若索引中无记录（例如旧版缓存），返回 null
     */
    fun get(imagesDir: File, srcHash: String): String? {
        val state = getState(imagesDir)
        ensureLoaded(imagesDir, state)
        return state.entries[srcHash]
    }

    /**
     * 写入或更新一条 `srcHash -> blobFileName` 映射。
     * 正常新增时仅向索引文件末尾追加 1 行（约 40 字节，避免并发写放大）；
     * 当废行数量达到压缩阈值时，自动执行原子快照压缩重写。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param srcHash 原始图片地址的 16 位 MD5
     * @param blobFileName 已原子落盘的物理 blob 文件名
     */
    fun put(imagesDir: File, srcHash: String, blobFileName: String) {
        require(srcHashRegex.matches(srcHash)) { "Illegal srcHash: $srcHash" }
        require(blobNameRegex.matches(blobFileName)) { "Illegal blob file name: $blobFileName" }
        val state = getState(imagesDir)
        ensureLoaded(imagesDir, state)
        state.lock.withLock {
            val previous = state.entries[srcHash]
            // 映射未发生变化时直接返回，零磁盘 IO
            if (previous == blobFileName) return
            state.entries[srcHash] = blobFileName
            if (previous != null) {
                // 覆盖了原有映射，旧行成为废行
                state.redundantLines++
            }
            if (shouldCompact(state)) {
                compactLocked(imagesDir, state)
            } else {
                appendLineLocked(imagesDir, "$srcHash\t$blobFileName\n")
            }
        }
    }

    /**
     * 原子写入去重 blob 文件。
     *
     * 流程：
     * 1. 若目标 `blobFileName` 已存在且字节长度一致，直接复用返回（零重复写盘）；
     * 2. 否则写入含“线程ID + 纳秒时间戳”的唯一临时文件，防止多线程同写同一 blob 时互踩；
     * 3. 关闭流后原子重命名为正式文件（若已有其他线程抢先写入，丢弃自身临时文件）。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param blobFileName 合法的 blob 文件名（`blob_<16位MD5>.<后缀>`）
     * @param bytes 图片最终字节数组
     * @return 落盘后的正式 blob 文件对象
     */
    fun writeBlobAtomic(imagesDir: File, blobFileName: String, bytes: ByteArray): File {
        require(blobNameRegex.matches(blobFileName)) { "Illegal blob file name: $blobFileName" }
        if (!imagesDir.exists()) {
            imagesDir.mkdirs()
        }
        val targetFile = File(imagesDir, blobFileName)
        // 去重快路径：内容相同且长度匹配的物理文件已存在，直接跳过磁盘写入
        if (targetFile.exists() && targetFile.length() == bytes.size.toLong()) {
            return targetFile
        }
        // 唯一临时文件名，确保并发写入同一内容哈希时彼此隔离
        val tmpFile = File(
            imagesDir,
            ".${blobFileName}.${tempFileSeq.incrementAndGet()}.${System.nanoTime()}.tmp"
        )
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
            }
            // CAS blob 内容不可变：若直接 renameTo 成功则原子完成
            if (tmpFile.renameTo(targetFile)) {
                return targetFile
            }
            // 若其他并发线程已抢先落盘了相同内容与长度的 blob，绝不删除现有文件，直接丢弃自身临时文件复用
            if (targetFile.exists() && targetFile.length() == bytes.size.toLong()) {
                tmpFile.delete()
                return targetFile
            }
            // 仅当目标文件异常（如长度不一致的残留坏文件）时才执行替换
            atomicReplace(tmpFile, targetFile)
        } catch (e: Exception) {
            tmpFile.delete()
            // 最终兜底：若异常发生时并发赢家已成功写出完整目标文件，同样直接复用
            if (targetFile.exists() && targetFile.length() == bytes.size.toLong()) {
                return targetFile
            }
            throw e
        }
        return targetFile
    }

    /**
     * 删除一条 `srcHash` 映射（在索引中追加墓碑行），并判断原 blob 是否已无任何其他引用。
     * 这样在用户刷新单张图片时，不会误删其他段落仍在共用的 blob 文件。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param srcHash 待移除的原始图片地址 16 位 MD5
     * @return Pair(原 blobFileName, 是否已无其他引用可安全删除物理文件)；若原无记录则返回 (null, false)
     */
    fun remove(imagesDir: File, srcHash: String): Pair<String?, Boolean> {
        val state = getState(imagesDir)
        ensureLoaded(imagesDir, state)
        state.lock.withLock {
            val removed = state.entries.remove(srcHash) ?: return null to false
            // 删除操作产生 1 条墓碑废行
            state.redundantLines++
            if (shouldCompact(state)) {
                compactLocked(imagesDir, state)
            } else {
                appendLineLocked(imagesDir, "$srcHash\t\n")
            }
            val isUnreferenced = !state.entries.containsValue(removed)
            return removed to isUnreferenced
        }
    }

    /**
     * 移除所有指向指定损坏 blob 文件名的映射条目（供 `hasImageContent()` 清理坏图时调用）。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param blobFileName 确认损坏的物理 blob 文件名
     */
    fun removeByBlobName(imagesDir: File, blobFileName: String) {
        val state = getState(imagesDir)
        ensureLoaded(imagesDir, state)
        state.lock.withLock {
            val removedKeys = mutableListOf<String>()
            state.entries.forEach { (srcHash, mappedBlob) ->
                if (mappedBlob == blobFileName) {
                    removedKeys.add(srcHash)
                }
            }
            if (removedKeys.isEmpty()) return
            removedKeys.forEach { key ->
                state.entries.remove(key)
                state.redundantLines++
            }
            if (shouldCompact(state)) {
                compactLocked(imagesDir, state)
            } else {
                val sb = StringBuilder()
                removedKeys.forEach { key ->
                    sb.append(key).append('\t').append('\n')
                }
                //细节批量落盘，效率较高
                appendLineLocked(imagesDir, sb.toString())
            }
        }
    }

    /**
     * 仅保留指定集合中的 `srcHash` 映射，并立即执行一次原子压缩（供漫画过期缓存清理使用）。
     *
     * @param imagesDir 书籍的 `images/` 目录
     * @param keepSrcHashes 需要保留的 `srcHash` 集合
     */
    fun retainOnly(imagesDir: File, keepSrcHashes: Set<String>) {
        val state = getState(imagesDir)
        ensureLoaded(imagesDir, state)
        state.lock.withLock {
            var changed = false
            val iterator = state.entries.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (!keepSrcHashes.contains(entry.key)) {
                    iterator.remove()
                    changed = true
                }
            }
            if (changed || state.redundantLines > 0) {
                compactLocked(imagesDir, state)
            }
        }
    }

    /**
     * 驱逐某本书在内存中的索引缓存（删书缓存或移动书籍目录时调用）。
     */
    fun evictCache(imagesDir: File) {
        bookStates.remove(imagesDir.absolutePath)
    }

    /**
     * 清空所有书籍在内存中的索引缓存（全局清空缓存或单元测试模拟 App 重启时调用）。
     */
    fun clearAllCache() {
        bookStates.clear()
    }

    /**
     * 判断当前废行数是否达到压缩阈值：
     * 1. 至少积攒 [COMPACT_MIN_REDUNDANT] 条废行（避免小文件频繁重写）；
     * 2. 且废行数达到当前有效记录数的一半（说明已足够冗余，值得整理一次）。
     */
    private fun shouldCompact(state: BookIndexState): Boolean {
        return state.redundantLines >= COMPACT_MIN_REDUNDANT &&
            state.redundantLines >= state.entries.size / 2
    }

    /**
     * 以追加模式向 `.image_index.tsv` 末尾写入一行或多行 UTF-8 文本（调用方必须已持有 `state.lock`）。
     */
    private fun appendLineLocked(imagesDir: File, text: String) {
        if (!imagesDir.exists()) {
            imagesDir.mkdirs()
        }
        val indexFile = File(imagesDir, INDEX_FILE_NAME)
        FileOutputStream(indexFile, true).use { fos ->
            fos.write(text.toByteArray(Charsets.UTF_8))
            fos.flush()
        }
    }

    /**
     * 原子压缩重写 `.image_index.tsv`（调用方必须已持有 `state.lock`）。
     * 将内存中最新的干净映射全量写入临时文件，调用 `fd.sync()` 刷盘后再原子替换正式文件。
     */
    private fun compactLocked(imagesDir: File, state: BookIndexState) {
        if (!imagesDir.exists()) {
            imagesDir.mkdirs()
        }
        val tmpFile = File(imagesDir, INDEX_TEMP_NAME)
        val targetFile = File(imagesDir, INDEX_FILE_NAME)
        try {
            FileOutputStream(tmpFile).use { fos ->
                val writer = fos.bufferedWriter(Charsets.UTF_8)
                state.entries.forEach { (srcHash, blobFileName) ->
                    writer.write(srcHash)
                    writer.write("\t")
                    writer.write(blobFileName)
                    writer.newLine()
                }
                writer.flush()
                // 确保临时文件内容已真正落盘后再替换，防止断电产生空文件
                fos.fd.sync()
            }
            atomicReplace(tmpFile, targetFile)
            state.redundantLines = 0
        } catch (e: Exception) {
            tmpFile.delete()
            throw e
        }
    }

    /**
     * 兼容 Android minSdk 21 的同目录原子文件替换。
     * 在 Android (ext4/f2fs) 与 POSIX 系统上 `renameTo` 同目录覆盖是原子操作；
     * 仅在返回 false（如 Windows 下覆盖已存在目标文件）时回退为先删后重命名。
     */
    private fun atomicReplace(tmpFile: File, targetFile: File) {
        if (tmpFile.renameTo(targetFile)) {
            return
        }
        // Windows 平台下 renameTo 无法直接覆盖已存在文件，做一次兼容回退
        if (targetFile.exists() && !targetFile.delete()) {
            throw IOException("Failed to delete existing file: ${targetFile.absolutePath}")
        }
        if (!tmpFile.renameTo(targetFile)) {
            throw IOException(
                "Failed to rename ${tmpFile.absolutePath} to ${targetFile.absolutePath}"
            )
        }
    }

}
