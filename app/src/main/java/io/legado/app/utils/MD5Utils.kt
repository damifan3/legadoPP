package io.legado.app.utils

import cn.hutool.crypto.digest.DigestUtil
import cn.hutool.crypto.digest.Digester
import java.io.InputStream
import kotlin.concurrent.getOrSet

/**
 * 将字符串转化为MD5
 */
@Suppress("unused")
object MD5Utils {

    private val threadLocal = ThreadLocal<Digester>()

    private val MD5Digester
        get() = threadLocal.getOrSet {
            DigestUtil.digester("MD5")
        }

    fun md5Encode(str: String?): String {
        return MD5Digester.digestHex(str)
    }

    fun md5Encode(inputStream: InputStream): String {
        return MD5Digester.digestHex(inputStream)
    }

    /**
     * 计算字节数组的 32 位十六进制 MD5 摘要。
     * 复用当前线程专属的 MD5Digester，避免频繁创建摘要实例，同时保证多线程安全。
     *
     * @param bytes 待计算摘要的原始字节数组（例如解密后的图片最终字节）
     * @return 32 位小写十六进制 MD5 字符串
     */
    fun md5Encode(bytes: ByteArray): String {
        return MD5Digester.digestHex(bytes)
    }

    fun md5Encode16(str: String): String {
        var reStr = md5Encode(str)
        reStr = reStr.substring(8, 24)
        return reStr
    }

    /**
     * 计算字节数组的 16 位 MD5 摘要（取 32 位 MD5 的第 8..23 位，与 [md5Encode16] 字符串版保持一致）。
     * 主要用于单书内容寻址去重（CAS），将图片最终字节内容映射为稳定的物理文件名。
     *
     * @param bytes 图片最终字节数组
     * @return 16 位小写十六进制 MD5 字符串
     */
    fun md5Encode16(bytes: ByteArray): String {
        return md5Encode(bytes).substring(8, 24)
    }
}
