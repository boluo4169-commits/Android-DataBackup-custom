package com.xayah.core.network.client

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import com.xayah.core.common.util.toPathString
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.WebDAVExtra
import com.xayah.core.network.R
import com.xayah.core.network.io.CountingFileRequestBody
import com.xayah.core.network.io.CountingOutputStreamImpl
import com.xayah.core.network.util.getExtraEntity
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.PathUtil
import com.xayah.core.util.SnapshotRemoteStore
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
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.xml.parsers.DocumentBuilderFactory

class WebDAVClientImpl(private val entity: CloudEntity, private val extra: WebDAVExtra) : CloudClient, SnapshotRemoteStore {
    private var client: OkHttpSardine? = null
    private var okHttpClient: OkHttpClient? = null

    /** 上传专用客户端：读超时单独放宽，见 [UPLOAD_TIMEOUT_SECONDS]。 */
    private var uploadClient: OkHttpClient? = null

    companion object {
        /**
         * 上传读超时。60 秒对「服务端收完再转存」的后端必然不够：
         * 实测 OpenList（手机模块）+ 移动云盘，2 GiB 分卷局域网几秒就传完，
         * 之后 OpenList 还要把这一片推给云盘，60 秒内回不了响应，
         * 客户端判读超时 → 整个备份失败，且一片都没传上去（2026-12-11）。
         * FTP 侧一直是 300 秒，这里取更宽松的 600 秒，仍保留连接与常规请求的短超时。
         */
        private const val UPLOAD_TIMEOUT_SECONDS = 600L
        private const val MAX_TEXT_BYTES = 4L * 1024L * 1024L
        private const val MAX_XML_BYTES = 16L * 1024L * 1024L
        private const val PROPFIND_BODY = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:">
              <d:prop>
                <d:resourcetype/>
                <d:getcontentlength/>
                <d:displayname/>
              </d:prop>
            </d:propfind>"""
    }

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

        okHttpClient = builder
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
        // 上传单独放宽：同一份 TLS 配置再 build 一个，两处互不影响
        uploadClient = builder
            .readTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(UPLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        client = OkHttpSardine(okHttpClient!!).apply {
            setCredentials(entity.user, entity.pass)
            list(entity.host)
        }
    }

    override fun disconnect() {
        client = null
        okHttpClient = null
        uploadClient = null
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

    override fun upload(src: String, dst: String, onUploading: (read: Long, total: Long) -> Unit) {
        val name = PathUtil.getFileName(src)
        val dstPath = "${getPath(dst)}/$name"
        log { "upload: $src to $dstPath" }
        val srcFile = File(src)
        // 上传走独立客户端：读/写超时放宽到 10 分钟，避免「服务端收完再转存」时被判读超时
        val http = uploadClient ?: throw NullPointerException("UploadClient is null.")
        val request = Request.Builder()
            .url(dstPath)
            .put(CountingFileRequestBody(srcFile, null) { written, total -> onUploading(written, total) })
            .header("Authorization", Credentials.basic(entity.user, entity.pass))
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("Upload failed: ${response.code}")
            }
        }
        // 上传后校验远端大小：跨网段/NAT 下数据连接可能在传输中途失效而服务端仍回 2xx，
        // 只判状态码会把残缺包当成功 —— 随后本地临时包被删，源数据只剩云端残包（2026-09-01
        // FTP 侧实测过同类「假成功」，5.8GiB 只到 4.4GiB）。与 FTP 实现保持一致。
        // 只在远端能报出有效大小（>0）时比对：部分 WebDAV 服务端不返回 getcontentlength，
        // 此时 size() 为 0/-1，不能据此误报。
        val srcFileSize = srcFile.length()
        // 必须传「相对路径」：size() 内部还会再走一次 getPath()，而 dstPath 已经是完整 URL，
        // 直接传会被拼成 "http://host/http://host/..." → 404（2026-09-13 实测，dufs 日志里
        // 可见 `PROPFIND /http://192.168.1.3:5000/...` 404），校验会静默失效。
        val remoteSize = runCatching { size("$dst/$name") }.getOrDefault(-1L)
        if (remoteSize > 0 && remoteSize != srcFileSize) {
            runCatching { deleteFile(dstPath) }
            throw IOException("Remote file size mismatch after upload: $remoteSize/$srcFileSize bytes. Transfer may have been truncated by the network, please check connectivity and retry.")
        }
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

    // ---------------------------------------------------------------------
    // SnapshotRemoteStore：严格语义，只把明确的 404 视为不存在，其余异常全部抛出。
    // 这些方法不使用 libsardine 的吞异常/宽松包装，直接走 OkHttp。
    // ---------------------------------------------------------------------

    private data class DavResponse(
        val href: String,
        val isDirectory: Boolean,
        val size: Long,
        val displayName: String?,
    )

    private class ResponseInputStream(
        private val response: Response,
        private val delegate: InputStream,
    ) : InputStream() {
        override fun read(): Int = delegate.read()
        override fun read(b: ByteArray): Int = delegate.read(b)
        override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
        override fun available(): Int = delegate.available()
        override fun close() {
            try {
                delegate.close()
            } finally {
                response.close()
            }
        }
    }

    private fun requireHttpClient(upload: Boolean = false): OkHttpClient {
        val http = if (upload) uploadClient else okHttpClient
        return http ?: throw IllegalStateException("WebDAV client is not connected")
    }

    private fun authorizationHeader(): String = Credentials.basic(entity.user, entity.pass)

    private fun normalizedRemotePath(path: String): String = path.trim().trim('/')

    private fun parentRemotePath(path: String): String {
        val normalized = normalizedRemotePath(path)
        val index = normalized.lastIndexOf('/')
        return if (index <= 0) "" else normalized.substring(0, index)
    }

    private fun davRequest(
        path: String,
        method: String,
        body: okhttp3.RequestBody? = null,
        headers: Map<String, String> = emptyMap(),
    ): Request {
        val builder = Request.Builder()
            .url(getPath(path))
            .header("Authorization", authorizationHeader())
        headers.forEach { (name, value) -> builder.header(name, value) }
        builder.method(method, body)
        return builder.build()
    }

    private fun httpFailure(operation: String, path: String, response: Response): IOException =
        IOException("WebDAV $operation failed for $path: HTTP ${response.code} ${response.message}")

    private fun readResponseBytes(response: Response, maxBytes: Long): ByteArray {
        val body = response.body ?: return ByteArray(0)
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IOException("WebDAV response too large: $contentLength > $maxBytes bytes")
        }
        val input = body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        input.use {
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) throw IOException("WebDAV response exceeded $maxBytes bytes")
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray()
    }

    private fun elementName(element: Element): String =
        (element.localName ?: element.tagName.substringAfter(':')).lowercase()

    private fun Element.childElements(): List<Element> {
        val result = mutableListOf<Element>()
        val children = childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) result += child
        }
        return result
    }

    private fun parseDavResponses(xml: String): List<DavResponse> {
        if (xml.contains("<!DOCTYPE", ignoreCase = true) || xml.contains("<!ENTITY", ignoreCase = true)) {
            throw IOException("Unsafe XML declaration in WebDAV response")
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val document = try {
            factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        } catch (e: Exception) {
            throw IOException("Failed to parse WebDAV PROPFIND response: ${e.message}", e)
        }
        val root = document.documentElement ?: throw IOException("Empty WebDAV PROPFIND response")
        if (elementName(root) != "multistatus") {
            throw IOException("Unexpected WebDAV PROPFIND root element: ${root.tagName}")
        }
        return root.childElements().filter { elementName(it) == "response" }.map { response ->
            val responseChildren = response.childElements()
            val href = responseChildren.firstOrNull { elementName(it) == "href" }?.textContent?.trim().orEmpty()
            if (href.isEmpty()) throw IOException("WebDAV PROPFIND response is missing href")

            var isDirectory = false
            var size = -1L
            var displayName: String? = null
            val props = mutableListOf<Element>()
            val propstats = responseChildren.filter { elementName(it) == "propstat" }
            if (propstats.isEmpty()) {
                responseChildren.filter { elementName(it) == "prop" }.forEach { props += it }
            } else {
                propstats.forEach { propstat ->
                    val status = propstat.childElements()
                        .firstOrNull { elementName(it) == "status" }
                        ?.textContent
                        ?.trim()
                        .orEmpty()
                    val statusOk = status.isEmpty() || Regex("""\s2\d\d(?:\s|$)""").containsMatchIn(status)
                    if (statusOk) {
                        propstat.childElements()
                            .firstOrNull { elementName(it) == "prop" }
                            ?.let { props += it }
                    }
                }
            }
            props.forEach { prop ->
                prop.childElements().forEach { child ->
                    when (elementName(child)) {
                        "resourcetype" -> {
                            if (child.childElements().any { elementName(it) == "collection" }) {
                                isDirectory = true
                            }
                        }
                        "getcontentlength" -> {
                            size = child.textContent.trim().toLongOrNull() ?: -1L
                        }
                        "displayname" -> {
                            displayName = child.textContent.trim().ifEmpty { null }
                        }
                    }
                }
            }
            if (href.endsWith("/")) isDirectory = true
            DavResponse(href = href, isDirectory = isDirectory, size = size, displayName = displayName)
        }
    }

    /** 执行 PROPFIND；明确 404 返回 null，其余非 2xx 或 XML 解析失败全部抛异常。 */
    private fun propfind(path: String, depth: Int): List<DavResponse>? {
        val request = davRequest(
            path = path,
            method = "PROPFIND",
            body = PROPFIND_BODY.toRequestBody("application/xml; charset=utf-8".toMediaType()),
            headers = mapOf("Depth" to depth.toString()),
        )
        val response = requireHttpClient().newCall(request).execute()
        if (response.code == 404) {
            response.close()
            return null
        }
        response.use {
            if (!it.isSuccessful) throw httpFailure("PROPFIND", path, it)
            val xml = readResponseBytes(it, MAX_XML_BYTES).toString(Charsets.UTF_8)
            return parseDavResponses(xml)
        }
    }

    private fun probeEntry(path: String): DavResponse? {
        val responses = propfind(path, 0) ?: return null
        return responses.firstOrNull()
            ?: throw IOException("WebDAV PROPFIND returned no entry for existing path: $path")
    }

    private fun remoteSizeStrict(path: String): Long? {
        val entry = probeEntry(path) ?: return null
        if (entry.size >= 0L) return entry.size
        // 少数 WebDAV 后端不返回 DAV:getcontentlength，退回 HEAD 的 Content-Length。
        val request = davRequest(path = path, method = "HEAD")
        requireHttpClient().newCall(request).execute().use { response ->
            if (response.code == 404) return null
            if (!response.isSuccessful) throw httpFailure("HEAD", path, response)
            return response.header("Content-Length")?.trim()?.toLongOrNull()
        }
    }

    private fun requireRemoteSize(path: String, expected: Long) {
        val actual = remoteSizeStrict(path)
            ?: throw IOException("Remote file disappeared after write: $path")
        if (actual != expected) {
            throw IOException("Remote file size mismatch for $path: actual=$actual expected=$expected")
        }
    }

    private fun putNewBytes(path: String, bytes: ByteArray, contentType: String) {
        val normalized = normalizedRemotePath(path)
        if (existsStrict(normalized)) throw IOException("Remote file already exists: $normalized")
        val request = davRequest(
            path = normalized,
            method = "PUT",
            body = bytes.toRequestBody(contentType.toMediaType()),
            headers = mapOf("If-None-Match" to "*"),
        )
        var attempted = false
        try {
            attempted = true
            requireHttpClient().newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpFailure("PUT", normalized, response)
            }
            requireRemoteSize(normalized, bytes.size.toLong())
        } catch (e: IOException) {
            if (attempted) runCatching { deleteFileStrict(normalized) }
            throw e
        }
    }

    override fun existsStrict(path: String): Boolean {
        return probeEntry(normalizedRemotePath(path)) != null
    }

    override fun listEntriesStrict(dir: String): List<SnapshotRemoteStore.RemoteEntry>? {
        val normalized = normalizedRemotePath(dir)
        val responses = propfind(normalized, 1) ?: return null
        val baseUrl: HttpUrl = getPath(normalized).let { if (it.endsWith("/")) it else "$it/" }.toHttpUrl()
        val targetSegments = baseUrl.pathSegments.filter { it.isNotEmpty() }
        val result = mutableListOf<SnapshotRemoteStore.RemoteEntry>()
        responses.forEach { response ->
            val resolved = baseUrl.resolve(response.href)
                ?: throw IOException("Invalid WebDAV href: ${response.href}")
            val segments = resolved.pathSegments.filter { it.isNotEmpty() }
            if (segments == targetSegments) return@forEach
            if (segments.size != targetSegments.size + 1 || segments.take(targetSegments.size) != targetSegments) {
                throw IOException("Unexpected WebDAV child href for $normalized: ${response.href}")
            }
            val name = segments.last()
            if (name.isEmpty() || name == "." || name == "..") {
                throw IOException("Invalid WebDAV child name in href: ${response.href}")
            }
            val isDirectory = response.isDirectory || response.href.endsWith("/")
            result += SnapshotRemoteStore.RemoteEntry(
                name = name,
                size = if (isDirectory) -1L else response.size,
                isDirectory = isDirectory,
            )
        }
        val duplicates = result.groupBy { it.name }.filterValues { it.size > 1 }.keys
        if (duplicates.isNotEmpty()) {
            throw IOException("Duplicate WebDAV children in $normalized: ${duplicates.sorted()}")
        }
        return result.sortedBy { it.name }
    }

    override fun readTextStrict(path: String): String? {
        val normalized = normalizedRemotePath(path)
        val request = davRequest(path = normalized, method = "GET")
        val response = requireHttpClient().newCall(request).execute()
        if (response.code == 404) {
            response.close()
            return null
        }
        response.use {
            if (!it.isSuccessful) throw httpFailure("GET", normalized, it)
            return readResponseBytes(it, MAX_TEXT_BYTES).toString(Charsets.UTF_8)
        }
    }

    override fun openInputStreamStrict(path: String): InputStream? {
        val normalized = normalizedRemotePath(path)
        val request = davRequest(path = normalized, method = "GET")
        val response = requireHttpClient().newCall(request).execute()
        if (response.code == 404) {
            response.close()
            return null
        }
        if (!response.isSuccessful) {
            val error = httpFailure("GET", normalized, response)
            response.close()
            throw error
        }
        val body = response.body
        if (body == null) {
            response.close()
            throw IOException("WebDAV GET returned an empty response body for $normalized")
        }
        return ResponseInputStream(response, body.byteStream())
    }

    override fun writeNewTextStrict(path: String, text: String) {
        val normalized = normalizedRemotePath(path)
        mkdirsStrict(parentRemotePath(normalized))
        putNewBytes(normalized, text.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8")
    }

    override fun uploadNewFileStrict(
        localFile: File,
        remoteDir: String,
        onUploading: (Long, Long) -> Unit,
    ) {
        if (!localFile.isFile) throw IOException("Local upload file does not exist: ${localFile.path}")
        val dir = normalizedRemotePath(remoteDir)
        val remotePath = if (dir.isEmpty()) localFile.name else "$dir/${localFile.name}"
        mkdirsStrict(dir)
        if (existsStrict(remotePath)) throw IOException("Remote file already exists: $remotePath")
        val request = davRequest(
            path = remotePath,
            method = "PUT",
            body = CountingFileRequestBody(localFile, null) { written, total -> onUploading(written, total) },
            headers = mapOf("If-None-Match" to "*"),
        )
        var attempted = false
        try {
            attempted = true
            requireHttpClient(upload = true).newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpFailure("PUT", remotePath, response)
            }
            requireRemoteSize(remotePath, localFile.length())
        } catch (e: IOException) {
            if (attempted) runCatching { deleteFileStrict(remotePath) }
            throw e
        }
    }

    override fun replaceTextStrict(path: String, text: String) {
        val normalized = normalizedRemotePath(path)
        val parent = parentRemotePath(normalized)
        mkdirsStrict(parent)
        val name = normalized.substringAfterLast('/')
        val tempName = ".$name.tmp-${UUID.randomUUID()}"
        val tempPath = if (parent.isEmpty()) tempName else "$parent/$tempName"
        writeNewTextStrict(tempPath, text)
        val destinationUrl = getPath(normalized)
        val request = davRequest(
            path = tempPath,
            method = "MOVE",
            headers = mapOf(
                "Destination" to destinationUrl,
                "Overwrite" to "T",
            ),
        )
        try {
            requireHttpClient().newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw httpFailure("MOVE", "$tempPath -> $normalized", response)
            }
        } catch (e: IOException) {
            runCatching { deleteFileStrict(tempPath) }
            throw e
        }
    }

    override fun deleteFileStrict(path: String) {
        val normalized = normalizedRemotePath(path)
        val request = davRequest(path = normalized, method = "DELETE")
        requireHttpClient().newCall(request).execute().use { response ->
            if (response.code == 404) return
            if (!response.isSuccessful) throw httpFailure("DELETE", normalized, response)
        }
    }

    override fun deleteDirRecursivelyStrict(dir: String) {
        val normalized = normalizedRemotePath(dir)
        val entries = listEntriesStrict(normalized) ?: return
        entries.forEach { entry ->
            val child = if (normalized.isEmpty()) entry.name else "$normalized/${entry.name}"
            if (entry.isDirectory) deleteDirRecursivelyStrict(child) else deleteFileStrict(child)
        }
        val request = davRequest(path = normalized, method = "DELETE")
        requireHttpClient().newCall(request).execute().use { response ->
            if (response.code == 404) return
            if (!response.isSuccessful) throw httpFailure("DELETE", normalized, response)
        }
    }

    override fun mkdirsStrict(dir: String) {
        val normalized = normalizedRemotePath(dir)
        if (normalized.isEmpty()) return
        var current = ""
        normalized.split('/').filter { it.isNotEmpty() }.forEach { segment ->
            current = if (current.isEmpty()) segment else "$current/$segment"
            if (!existsStrict(current)) {
                val request = davRequest(
                    path = current,
                    method = "MKCOL",
                    body = ByteArray(0).toRequestBody(null),
                )
                requireHttpClient().newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        // 并发创建时 MKCOL 可能返回 405；只有再次严格确认目录已存在才接受。
                        if (response.code != 405 || !existsStrict(current)) {
                            throw httpFailure("MKCOL", current, response)
                        }
                    }
                }
            }
        }
    }
}