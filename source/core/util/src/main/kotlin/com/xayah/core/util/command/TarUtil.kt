package com.xayah.core.util.command

import com.xayah.core.common.util.toSpaceString
import com.xayah.core.common.util.trim
import com.xayah.core.util.SymbolUtil
import com.xayah.core.util.model.ShellResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

object Tar {
    private suspend fun execute(vararg args: String): ShellResult = BaseUtil.execute("tar", *args)

    /** Publish by rename so failed compression and legacy hard links cannot damage old archives. */
    private suspend fun writeArchive(
        dst: String,
        extra: String = "",
        allowReadableWarnings: Boolean = false,
        write: suspend (String) -> ShellResult,
    ): ShellResult {
        val temporary = "$dst.tmp-${UUID.randomUUID()}"
        try {
            val result = write(temporary)
            if (!result.isSuccess) {
                val readableWarning = allowReadableWarnings && result.code in 1..2 && test(temporary, extra).isSuccess
                if (!readableWarning) return result
            }
            val publish = BaseUtil.execute(
                "test", "-s", SymbolUtil.shellQuote(temporary), "&&",
                // A new archive must never inherit an old skip decision or checksum.
                "rm", "-f", SymbolUtil.shellQuote("$dst.manifest"), SymbolUtil.shellQuote("$dst.md5"), "&&",
                "mv", "-f", SymbolUtil.shellQuote(temporary), SymbolUtil.shellQuote(dst),
            )
            return ShellResult(code = publish.code, input = result.input, out = result.out + publish.out)
        } finally {
            withContext(NonCancellable) {
                BaseUtil.execute("rm", "-f", SymbolUtil.shellQuote(temporary), log = false)
            }
        }
    }

    /** 列出归档内的路径清单（只读，不解压）。用于恢复前报告哪些文件会被跳过。 */
    suspend fun list(src: String): ShellResult = execute("-tf", SymbolUtil.shellQuote(src))

    /**
     * 同上，但支持压缩归档。[extra] 为 `CompressionType.decompressPara`（"zstd" 等），
     * 非空时走 `zstd -d -c "$src" | tar -tf -`，与 [decompress] / [test] 的压缩分支同口径。
     */
    suspend fun list(src: String, extra: String): ShellResult = if (extra.isEmpty()) {
        list(src)
    } else {
        BaseUtil.execute(
            "zstd",
            "-d",
            "-c",
            SymbolUtil.shellQuote(src),
            "|",
            "tar",
            "-tf",
            "-",
        )
    }

    suspend fun compressInCur(cur: String, src: String, dst: String, extra: String): ShellResult {
        return writeArchive(dst) { output ->
            // src is an internal glob (./*.apk); expand it after changing directory in this command.
            BaseUtil.execute(
                "( cd", SymbolUtil.shellQuote(cur), "&& tar --totals -cpf -", src,
                if (extra.isEmpty()) "" else "| $extra",
                ">", SymbolUtil.shellQuote(output), ")",
            )
        }
    }

    /**
     * 方案② 本机快照：只打 [listFile] 里列出的条目，不整目录打包。
     *
     * [listFile] 每行一条相对 [srcDir] 的路径（如 `DCIM/a.jpg`），由调用方用
     * `rootService.writeText` 写好；命令行先 `cd` 到 [srcDir]，所以归档里的路径
     * 与 `MediumBackupUtil` 打包出来的完全同构，现有恢复链路不用改。
     * 只打冲突文件而不是整个相册目录，是为了避免几十 GB 的无谓 IO。
     */
    suspend fun compressFromList(srcDir: String, listFile: String, dst: String, extra: String): ShellResult =
        writeArchive(dst) { output ->
            BaseUtil.execute(
                "tar", "--totals", "-cpf", "-",
                "-C", SymbolUtil.shellQuote(srcDir),
                "-T", SymbolUtil.shellQuote(listFile),
                if (extra.isEmpty()) "" else "| $extra",
                ">", SymbolUtil.shellQuote(output),
            )
        }

    suspend fun compress(exclusionList: List<String>, h: String, srcDir: String, src: String, dst: String, extra: String): ShellResult =
        writeArchive(dst, extra, allowReadableWarnings = true) { output ->
            val exclusion = exclusionList.trim().map { "--exclude=${SymbolUtil.shellQuote(it)}" }.toSpaceString()
            if (extra.isEmpty()) {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    SymbolUtil.shellQuote(srcDir),
                    "--",
                    SymbolUtil.shellQuote(src),
                    ">",
                    SymbolUtil.shellQuote(output),
                )
            } else {
                // tar --totals "$exclusion" $h -cpf - -C "$srcDir" -- "$src" | $extra > "$dst"
                execute(
                    "--totals",
                    exclusion,
                    h,
                    "-cpf",
                    "-",
                    "-C",
                    SymbolUtil.shellQuote(srcDir),
                    "--",
                    SymbolUtil.shellQuote(src),
                    "|",
                    extra,
                    ">",
                    SymbolUtil.shellQuote(output),
                )
            }
        }

    suspend fun test(src: String, extra: String): ShellResult = if (extra.isEmpty()) {
        // tar -tf "$src" > /dev/null 2>&1
        execute(
            "-tf",
            SymbolUtil.shellQuote(src),
            ">",
            "/dev/null",
            "2>&1",
        )
    } else {
        // zstd -d -c "$src" | tar -tf - > /dev/null 2>&1
        BaseUtil.execute(
            "zstd",
            "-d",
            "-c",
            SymbolUtil.shellQuote(src),
            "|",
            "tar",
            "-tf",
            "-",
            ">",
            "/dev/null",
            "2>&1",
        )
    }

    suspend fun decompress(src: String, dst: String, extra: String): ShellResult = run {
        if (extra.isEmpty()) {
            // tar --totals -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                "-xmpf",
                SymbolUtil.shellQuote(src),
                "-C",
                SymbolUtil.shellQuote(dst),
            )
        } else {
            // zstd -d -c "$src" | tar --totals -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                SymbolUtil.shellQuote(src),
                "|",
                "tar",
                "--totals",
                "-xmpf",
                "-",
                "-C",
                SymbolUtil.shellQuote(dst),
            )
        }
    }

    /**
     * [clear] 现在是「恢复冲突参数」，由 `resolveRestoreConflictArgs()` 从枚举生成：
     * `--overwrite` / `--skip-old-files` / `--backup=numbered` / `--recursive-unlink` 之一。
     * 调用方不得传入外部自由文本（会拼进 root shell 命令）。
     */
    suspend fun decompress(exclusionList: List<String>, clear: String, m: Boolean, src: String, dst: String, extra: String): ShellResult = run {
        val exclusion = exclusionList.trim().map { "--exclude=${SymbolUtil.shellQuote(it)}" }.toSpaceString()
        if (extra.isEmpty()) {
            // tar --totals "$exclusion" $clear -xmpf "$src" -C "$dst"
            execute(
                "--totals",
                exclusion,
                clear,
                if (m) "-xmpf" else "-xpf",
                SymbolUtil.shellQuote(src),
                "-C",
                SymbolUtil.shellQuote(dst),
            )
        } else {
            // zstd -d -c "$src" | tar --totals "$exclusion" $clear -xmpf - -C "$dst"
            BaseUtil.execute(
                "zstd",
                "-d",
                "-c",
                SymbolUtil.shellQuote(src),
                "|",
                "tar",
                "--totals",
                exclusion,
                clear,
                if (m) "-xmpf" else "-xpf",
                "-",
                "-C",
                SymbolUtil.shellQuote(dst),
            )
        }
    }
}
