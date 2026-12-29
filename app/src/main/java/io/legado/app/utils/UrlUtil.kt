package io.legado.app.utils

import io.legado.app.BuildConfig
import io.legado.app.constant.AppLog
import io.legado.app.constant.AppPattern
import io.legado.app.constant.AppPattern.semicolonRegex
import io.legado.app.help.config.AppConfig
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.CustomUrl
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

object UrlUtil {

    // 有时候文件名在query里，截取path会截到其他内容
    // https://www.example.com/download.php?filename=文件.txt
    // https://www.example.com/txt/文件.txt?token=123456
    private val unExpectFileSuffixs = arrayOf(
        "php", "html"
    )

    fun replaceReservedChar(text: String): String {
        return text.replace("%", "%25")
            .replace(" ", "%20")
            .replace("\"", "%22")
            .replace("#", "%23")
            .replace("&", "%26")
            .replace("(", "%28")
            .replace(")", "%29")
            .replace("+", "%2B")
            .replace(",", "%2C")
            .replace("/", "%2F")
            .replace(":", "%3A")
            .replace(";", "%3B")
            .replace("<", "%3C")
            .replace("=", "%3D")
            .replace(">", "%3E")
            .replace("?", "%3F")
            .replace("@", "%40")
            .replace("\\", "%5C")
            .replace("|", "%7C")
    }


    /* 阅读定义的url,{urlOption} */
    fun getFileName(analyzeUrl: AnalyzeUrl): String? {
        return getFileName(analyzeUrl.url, analyzeUrl.headerMap)
    }

    /**
     * 根据网络url获取文件信息 文件名
     */
    @Suppress("MemberVisibilityCanBePrivate")
    fun getFileName(fileUrl: String, headerMap: Map<String, String>? = null): String? {
        return kotlin.runCatching {
            val url = URL(fileUrl)
            var fileName: String? = getFileNameFromPath(url)
            if (fileName == null) {
                fileName = getFileNameFromResponseHeader(url, headerMap)
            }
            fileName
        }.getOrNull()
    }

    @Suppress("MemberVisibilityCanBePrivate")
    private fun getFileNameFromResponseHeader(
        url: URL,
        headerMap: Map<String, String>? = null
    ): String? {
        // HEAD方式获取链接响应头信息
        val conn: HttpURLConnection = url.openConnection() as HttpURLConnection
        conn.requestMethod = "HEAD"
        // 下载链接可能还需要header才能成功访问
        headerMap?.forEach { (key, value) ->
            conn.setRequestProperty(key, value)
        }
        // 禁止重定向 否则获取不到响应头返回的Location
        conn.instanceFollowRedirects = false
        conn.connect()

        if (AppConfig.recordLog || BuildConfig.DEBUG) {
            val headers = conn.headerFields
            val headersString = buildString {
                headers.forEach { (key, value) ->
                   value.forEach {
                       append(key)
                       append(": ")
                       append(it)
                       append("\n")
                   }
               }
            }
            AppLog.put("$url response header:\n$headersString")
        }

        // val fileSize = conn.getContentLengthLong() / 1024
        /** Content-Disposition 存在三种情况 文件名应该用引号 有些用空格
         * filename="filename"
         * filename*="charset''filename"
         */
        val raw: String? = conn.getHeaderField("Content-Disposition")
        // Location跳转到实际链接
        val redirectUrl: String? = conn.getHeaderField("Location")

        return if (raw != null) {
            val fileNames = raw.split(semicolonRegex).filter { it.contains("filename") }
            val names = hashSetOf<String>()
            fileNames.forEach {
                val fileName = it.substringAfter("=")
                    .trim()
                    .replace("^\"".toRegex(), "")
                    .replace("\"$".toRegex(), "")
                if (it.contains("filename*")) {
                    val data = fileName.split("''")
                    names.add(URLDecoder.decode(data[1], data[0]))
                } else {
                    names.add(fileName)
                    /* 好像不用这样
                    names.add(
                            String(
                            fileName.toByteArray(StandardCharsets.ISO_8859_1),
                            StandardCharsets.UTF_8
                        )
                    )
                    */
                }
           }
           names.firstOrNull()
        } else if (redirectUrl != null) {
            val newUrl= URL(URLDecoder.decode(redirectUrl, "UTF-8"))
            getFileNameFromPath(newUrl)
        } else {
            AppLog.put("Cannot obtain URL file name, enable recordLog for response header")
            null
        }
    }
    
    private fun getFileNameFromPath(fileUrl: URL): String? {
        val path = fileUrl.path ?: return null
        val suffix = getSuffix(path, "")
        return if (
           suffix != "" && !unExpectFileSuffixs.contains(suffix)
        ) {
            path.substringAfterLast("/")
        } else {
            AppLog.put("getFileNameFromPath: Unexpected file suffix: $suffix")
            null
        }
    }

    private val fileSuffixRegex = Regex("^[a-z\\d]+$", RegexOption.IGNORE_CASE)

    /**
     * 剥离图片地址尾部附带的 Legado 请求或样式参数（例如 ,{"style":"TEXT","type":"qd","click":"showCmt(...)"}）。
     * 因为 AppPattern.dataUriRegex 中的 .* 是贪婪匹配，必须在 Base64 解码或哈希去重前先剔除尾部 JSON 参数。
     *
     * @param src 原始图片地址字符串
     * @return 去除首尾空白及尾部 JSON 参数后的纯图片地址或纯 Data URL
     */
    fun stripImageUrlOptions(src: String): String {
        val trimmedSrc = src.trim()
        // AnalyzeUrl.paramPattern 为 \s*,\s*(?=\{)，与 Legado 全局 URL 参数切分规则保持一致
        val optionMatcher = AnalyzeUrl.paramPattern.matcher(trimmedSrc)
        return if (optionMatcher.find()) {
            trimmedSrc.substring(0, optionMatcher.start()).trim()
        } else {
            trimmedSrc
        }
    }

    /**
     * 从 Data URL 的 MIME 类型头推导真实图片文件扩展名（供落盘后缀探测兜底使用）。
     *
     * @param src 原始图片地址字符串（可含尾部 JSON 参数）
     * @param default 无法识别 MIME 类型时的兜底扩展名，默认 "jpg"
     * @return 不含点号的文件扩展名，如 "svg"、"png"、"jpg"、"gif"、"webp"
     */
    fun getDataUrlImageSuffix(src: String, default: String = "jpg"): String {
        val cleanUrl = stripImageUrlOptions(src)
        if (!cleanUrl.startsWith("data:", ignoreCase = true)) {
            return default
        }
        // 形如 data:image/svg+xml;base64,... -> 提取 "image/svg+xml"
        val mimeType = cleanUrl
            .substringAfter("data:")
            .substringBefore(";")
            .substringBefore(",")
            .trim()
            .lowercase()
        return when (mimeType) {
            "image/svg+xml" -> "svg"
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            else -> default
        }
    }

    /**
     * 通过文件头魔数（Magic Bytes）或 XML/SVG 文本特征探测图片真实格式后缀。
     * 即使 URL 没有后缀、写错成 .jpg，或经过 imageDecode 解密改变了格式，也能给出准确扩展名。
     *
     * @param bytes 图片最终字节数组
     * @param fallback 无法从字节头识别时的兜底扩展名（默认 "jpg"）
     * @return 不含点号的小写扩展名，如 "png"、"jpg"、"gif"、"webp"、"bmp"、"svg"
     */
    fun detectImageSuffix(bytes: ByteArray, fallback: String = "jpg"): String {
        // PNG 文件头固定 8 字节：89 50 4E 47 0D 0A 1A 0A
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
        ) {
            return "png"
        }
        // JPEG 文件头固定 3 字节：FF D8 FF
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "jpg"
        }
        // GIF 文件头：GIF87a 或 GIF89a
        if (bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte()
        ) {
            return "gif"
        }
        // WebP 文件头：前 4 字节为 RIFF，第 8..11 字节为 WEBP
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        // BMP 文件头：前 2 字节为 BM
        if (bytes.size >= 2 &&
            bytes[0] == 'B'.code.toByte() &&
            bytes[1] == 'M'.code.toByte()
        ) {
            return "bmp"
        }
        // SVG 属于 XML 文本，跳过可选 UTF-8 BOM（EF BB BF）与前导空白后匹配 "<svg" 或 "<?xml"
        if (isSvgBytes(bytes)) {
            return "svg"
        }
        return fallback
    }

    /**
     * 判断字节数组头部是否符合 SVG / XML 文档特征（不区分大小写，忽略 UTF-8 BOM 与前导空白）。
     *
     * @param bytes 待检测字节数组
     * @return true 表示以 "<svg" 或 "<?xml" 开头
     */
    fun isSvgBytes(bytes: ByteArray): Boolean {
        var offset = 0
        // 跳过可选的 UTF-8 BOM（EF BB BF）
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            offset = 3
        }
        // 跳过空格、制表符、换行与回车等 ASCII 空白字符
        while (offset < bytes.size) {
            val ch = bytes[offset].toInt() and 0xFF
            if (ch == ' '.code || ch == '\t'.code || ch == '\n'.code || ch == '\r'.code) {
                offset++
            } else {
                break
            }
        }
        if (offset >= bytes.size) return false
        // 仅截取开头少量字节进行 ASCII 前缀比较，避免把大图整块转成 String 浪费内存
        val checkLen = minOf(bytes.size - offset, 6)
        val header = String(bytes, offset, checkLen, Charsets.US_ASCII).lowercase()
        return header.startsWith("<svg") || header.startsWith("<?xml")
    }

    /* 获取合法的文件后缀 */
    fun getSuffix(str: String, default: String? = null): String {
        val suffix = CustomUrl(str).getUrl()
            .substringAfterLast("/")
            .substringBefore("?")
            .substringBefore("#")
            .substringAfterLast(".", "")
        //检查截取的后缀字符是否合法 [a-zA-Z0-9]
        return if (suffix.length > 5 || !suffix.matches(fileSuffixRegex)) {
            if (default == null) {
                AppLog.put("Cannot find legal suffix:\n target: $str\n suffix: $suffix")
            }
            default ?: "ext"
        } else {
            suffix
        }
    }

}
