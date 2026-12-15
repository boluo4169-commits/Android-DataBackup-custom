package com.xayah.core.network.client

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import com.xayah.core.common.util.toPathString
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.WebDAVExtra
import com.xayah.core.network.R
import com.xayah.core.network.io.CountingOutputStreamImpl
import com.xayah.core.network.util.getExtraEntity
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.toPathList
import com.xayah.core.util.withMainContext
import com.xayah.libpickyou.PickYouLauncher
import com.xayah.libpickyou.parcelables.DirChildrenParcelable
import com.xayah.libpickyou.parcelables.FileParcelable
import com.xayah.libpickyou.ui.model.PickerType
import com.xayah.libsardine.DavResource
import com.xayah.libsardine.impl.OkHttpSardine
import com.xayah.libsardine.impl.SardineException
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class WebDAVClientImpl(private val entity: CloudEntity, private val extra: WebDAVExtra) : CloudClient {
    private var client: OkHttpSardine? = null
    private var uploader: WebDAVUploader? = null

    private fun log(msg: () -> String): String = run {
        LogUtil.log { "WebDAVClientImpl" to msg() }
        msg()
    }

    private fun getPath(path: String) = "${entity.host.trimEnd('/')}/${encodePath(path.trimStart('/'))}"

    private fun encodePath(path: String) = path.split("/").joinToString("/") { Uri.encode(it) }

    private fun withClient(block: (client: OkHttpSardine) -> Unit) = run {
        if (client == null) throw NullPointerException("Client is null.")
        block(client!!)
    }

    // insecure 是用户为自签名证书 WebDAV 主动开启的选项，信任策略仅在 extra.insecure = true 时生效
    @SuppressLint("TrustAllX509TrustManager")
    override fun connect() {
        // insecure 开关仅用于信任自签名 HTTPS 证书；明文 http 与原版行为一致，直接放行。
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
        if (extra.insecure) {
            try {
                val trustAllCerts = arrayOf<TrustManager>(
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                    }
                )

                val sslContext = SSLContext.getInstance("SSL")
                sslContext.init(null, trustAllCerts, SecureRandom())

                builder.sslSocketFactory(sslContext.socketFactory, trustAllCerts[0] as X509TrustManager)
                builder.hostnameVerifier { _, _ -> true }
            } catch (_: Exception) {
                // do nothing
            }
        }

        val http = builder.build()
        client = OkHttpSardine(http).apply {
            setCredentials(entity.user, entity.pass)
            list(entity.host)
        }
        uploader = WebDAVUploader(http, log = { message -> log { message } })
    }

    override fun disconnect() {
        client = null
        uploader = null
    }

    override fun mkdir(dst: String) = withClient { client ->
        log { "mkdir: ${getPath(dst)}" }
        client.createDirectory(getPath(dst))
    }

    override fun mkdirRecursively(dst: String) = withClient { client ->
        val dirs = dst.split("/")
        var currentDir = ""
        for (i in dirs) {
            currentDir += "/$i"
            currentDir = currentDir.trimStart('/')
            if (client.exists(getPath(currentDir)).not()) mkdir(currentDir)
        }
    }

    override fun renameTo(src: String, dst: String) = withClient { client ->
        log { "renameTo: from ${getPath(src)} to ${getPath(dst)}" }
        client.move(getPath(src), getPath(dst), false)
    }

    override suspend fun upload(src: String, dst: String, onUploading: (read: Long, total: Long) -> Unit) {
        val name = PathUtil.getFileName(src)
        val dstPath = "${getPath(dst)}/$name"
        checkNotNull(uploader) { "WebDAV client is not connected." }.upload(
            file = File(src),
            url = dstPath,
            authorization = Credentials.basic(entity.user, entity.pass),
            remoteSize = {
                try {
                    size("$dst/$name")
                } catch (e: SardineException) {
                    throw WebDAVUploader.HttpError(e.statusCode).apply { initCause(e) }
                }
            },
            onUploading = onUploading,
        )
    }

    override fun download(src: String, dst: String, onDownloading: (written: Long, total: Long) -> Unit) = withClient { client ->
        val name = PathUtil.getFileName(src)
        val dstPath = "${dst}/$name"
        log { "download: ${getPath(src)} to $dstPath" }
        val dstOutputStream = File(dstPath).outputStream()
        val srcInputStream = client.get(getPath(src))
        // 接进度回调：远端总大小未知，total 传 -1
        val countingStream = CountingOutputStreamImpl(dstOutputStream, -1) { written, total -> onDownloading(written, total) }
        srcInputStream.copyTo(countingStream)
        countingStream.close()
        srcInputStream.close()
        dstOutputStream.close()
    }

    override fun deleteFile(src: String) = withClient { client ->
        log { "deleteFile: ${getPath(src)}" }
        client.delete(getPath(src))
    }

    override fun removeDirectory(src: String) = withClient { client ->
        log { "removeDirectory: ${getPath(src)}" }
        client.delete(getPath(src))
    }

    private fun clearEmptyDirectoriesRecursivelyInternal(src: String): Boolean {
        var isEmpty = true
        withClient { client ->
            val resources: List<DavResource> = client.list(src)

            for (res in resources) {
                if (!res.isDirectory) {
                    isEmpty = false
                } else {
                    if (clearEmptyDirectoriesRecursivelyInternal(res.path).not()) {
                        isEmpty = false
                    }
                }
            }

            if (isEmpty) {
                client.delete(src)
            }

        }
        return isEmpty
    }


    override fun clearEmptyDirectoriesRecursively(src: String) {
        clearEmptyDirectoriesRecursivelyInternal(getPath(src))
    }

    override fun deleteRecursively(src: String) = removeDirectory(src)

    override fun listFiles(src: String): DirChildrenParcelable {
        val files = mutableListOf<FileParcelable>()
        val directories = mutableListOf<FileParcelable>()
        withClient { client ->
            val resources = client.list(getPath(src))
            for ((index, resource) in resources.withIndex()) {
                if (index == 0) continue
                val creationTime = runCatching { resource.creation.time }.getOrDefault(0)
                val fileParcelable = FileParcelable(resource.name, creationTime)
                if (resource.isDirectory) directories.add(fileParcelable)
                else files.add(fileParcelable)
            }
        }
        files.sortBy { it.name }
        directories.sortBy { it.name }
        return DirChildrenParcelable(files = files, directories = directories)
    }

    private fun walkFileTreeRecursively(src: String): List<PathParcelable> {
        val pathParcelableList = mutableListOf<PathParcelable>()
        val files = listFiles(src)
        for (i in files.files) {
            pathParcelableList.add(PathParcelable("${src}/${i.name}"))
        }
        for (i in files.directories) {
            pathParcelableList.addAll(walkFileTreeRecursively("${src}/${i.name}"))
        }
        return pathParcelableList
    }

    override fun walkFileTree(src: String): List<PathParcelable> {
        val pathParcelableList = mutableListOf<PathParcelable>()
        withClient { client ->
            val srcFile = client.list(getPath(src))[0]
            if (srcFile.isDirectory) {
                pathParcelableList.addAll(walkFileTreeRecursively(src))
            } else {
                pathParcelableList.add(PathParcelable(src))
            }
        }
        return pathParcelableList
    }

    // 404 = 不存在；其余异常（网络故障、认证失败等）必须抛出，
    // 吞掉会把「服务器连不上」误判成「目标不存在」，误导保留历史备份的归档判断。
    override fun exists(src: String): Boolean = try {
        withClient { client -> client.list(getPath(src)) }
        true
    } catch (e: SardineException) {
        if (e.statusCode == 404) false else throw e
    }

    private fun sizeRecursively(src: String): Long {
        var size = 0L
        withClient { client ->
            val files = listFiles(src)
            for (i in files.files) {
                size += client.list(getPath("${src}/${i.name}"))[0].contentLength
            }
            for (i in files.directories) {
                size("${src}/${i.name}")
            }
        }
        return size
    }

    override fun size(src: String): Long {
        var size = 0L
        withClient { client ->
            val srcFile = client.list(getPath(src))[0]
            size += if (srcFile.isDirectory) {
                sizeRecursively(src)
            } else {
                srcFile.contentLength
            }
        }
        log { "size: $size, $src" }
        return size
    }

    override suspend fun testConnection() {
        connect()
        disconnect()
    }

    private fun handleOriginalPath(path: String): String = run {
        val pathSplit = path.toPathList().toMutableList()
        // Remove “$Cloud:”
        pathSplit.removeFirstOrNull()
        pathSplit.toPathString()
    }

    override suspend fun setRemote(context: Context, onSet: suspend (remote: String, extra: String) -> Unit) {
        val extra = entity.getExtraEntity<WebDAVExtra>()!!
        connect()
        val prefix = "${context.getString(R.string.cloud)}:"
        val pickYou = PickYouLauncher(
            checkPermission = false,
            traverseBackend = { listFiles(it.replaceFirst(prefix, "")) },
            mkdirsBackend = { parent, child ->
                runCatching { mkdirRecursively(handleOriginalPath("$parent/$child")) }.isSuccess
            },
            title = context.getString(R.string.select_target_directory),
            pickerType = PickerType.DIRECTORY,
            rootPathList = listOf(prefix),
            defaultPathList = listOf(prefix),
        )
        withMainContext {
            val pathString = pickYou.awaitLaunch(context)
            onSet(handleOriginalPath(pathString), GsonUtil().toJson(extra))
        }
        disconnect()
    }
}
