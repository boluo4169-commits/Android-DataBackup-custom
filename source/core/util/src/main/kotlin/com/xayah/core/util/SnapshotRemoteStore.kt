package com.xayah.core.util

import java.io.File
import java.io.InputStream

/**
 * 文件级增量快照的严格远端存储抽象。
 *
 * 约定：
 * - 任何网络、认证、协议或解析失败都必须抛异常，不能吞掉。
 * - 只有明确确认“不存在”时才允许返回 null/false。
 * - 对象文件不可变：writeNew / uploadNew 系列方法 在目标已存在时必须失败，绝不能覆盖。
 * - openInputStreamStrict 返回的流必须按远端实际字节读取，调用方负责关闭；不得整文件载入内存。
 * - 该接口不依赖 Android/CloudClient，便于在 JVM 单测中用 fake 完整验证提交顺序与失败回滚。
 */
interface SnapshotRemoteStore {
    data class RemoteEntry(
        val name: String,
        val size: Long,
        val isDirectory: Boolean,
    )

    /** 严格存在性：只有明确不存在才返回 false；网络/认证错误必须抛出。 */
    fun existsStrict(path: String): Boolean

    /**
     * 列出目录的直接子项。
     * 目录明确不存在时返回 null；其他任何错误必须抛出。
     */
    fun listEntriesStrict(dir: String): List<RemoteEntry>?

    /** 读取 UTF-8 文本。文件明确不存在时返回 null；其他任何错误必须抛出。 */
    fun readTextStrict(path: String): String?

    /**
     * 打开远端文件的只读流。文件明确不存在时返回 null；其他任何错误必须抛出。
     * 调用方负责关闭；实现不得把整个对象合并或整体缓存到内存。
     */
    fun openInputStreamStrict(path: String): InputStream?

    /** 写入一个尚不存在的文本文件；目标已存在时必须失败，绝不覆盖。 */
    fun writeNewTextStrict(path: String, text: String)

    /** 将本地文件上传到 remoteDir（远端文件名取 localFile.name）；目标已存在时必须失败。 */
    fun uploadNewFileStrict(localFile: File, remoteDir: String, onUploading: (Long, Long) -> Unit = { _, _ -> })

    /**
     * 替换一个文本文件（仅用于可变 head 指针）。
     * 实现应尽量采用“先写临时文件并校验，再替换”的方式；失败时尽量保留原内容。
     */
    fun replaceTextStrict(path: String, text: String)

    fun deleteFileStrict(path: String)

    fun deleteDirRecursivelyStrict(dir: String)

    fun mkdirsStrict(dir: String)
}
