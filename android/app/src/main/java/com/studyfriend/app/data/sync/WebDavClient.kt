package com.studyfriend.app.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** WebDAV 传输层抽象（方便单测注入 Fake 实现与 MockWebServer 验证） */
interface WebDavTransport {
    suspend fun testConnection()
    suspend fun ensureDir(relPath: String)
    suspend fun getBytes(relPath: String): ByteArray?
    suspend fun putBytes(relPath: String, bytes: ByteArray, contentType: String = "application/json; charset=utf-8")
    suspend fun exists(relPath: String): Boolean
    suspend fun delete(relPath: String)
}

/**
 * 基于 OkHttp 4.12 的轻量 WebDAV 客户端（适配坚果云、Nextcloud、群晖等标准服务）：
 * - Basic Auth 显式 UTF-8 编码；
 * - 逐段通过 HttpUrl.Builder 安全编码路径，杜绝双斜杠与中文转义坑；
 * - PROPFIND 验连通、MKCOL 幂等建目录（把 405 视为目录已存在）。
 */
class OkHttpWebDavClient(
    baseUrl: String,
    username: String,
    password: String,
    remoteDir: String = WebDavConfig.DEFAULT_REMOTE_DIR,
    private val client: OkHttpClient = defaultHttpClient,
) : WebDavTransport {

    private val rootUrl: HttpUrl
    private val authHeader = Credentials.basic(username.trim(), password, Charsets.UTF_8)
    private val baseSegments: List<String>

    init {
        val normalized = baseUrl.trim().trimEnd('/') + "/"
        rootUrl = normalized.toHttpUrlOrNull()
            ?: throw WebDavException("服务器地址格式不正确，请填写完整 http/https 地址")
        baseSegments = remoteDir.trim().split('/').map { it.trim() }.filter { it.isNotEmpty() }
    }

    override suspend fun testConnection() {
        val url = buildUrl("")
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .header("Depth", "0")
            .method("PROPFIND", ByteArray(0).toRequestBody(null))
            .build()
        val needRootProbe = execute(req) { resp ->
            when (resp.code) {
                200, 207 -> false
                // 某些 WebDAV 服务器根路径没建过目录也会对 PROPFIND 返回 404，此时对父级目录探测一下，确认鉴权本身有效
                404 -> true
                else -> throw mapHttpError(resp.code, "连接测试失败")
            }
        }
        if (needRootProbe) probeServerRoot()
    }

    private suspend fun probeServerRoot() {
        val req = Request.Builder()
            .url(rootUrl)
            .header("Authorization", authHeader)
            .header("Depth", "0")
            .method("PROPFIND", ByteArray(0).toRequestBody(null))
            .build()
        execute(req) { resp ->
            if (resp.code !in listOf(200, 207)) {
                throw mapHttpError(resp.code, "服务器根目录不可访问")
            }
        }
    }

    override suspend fun ensureDir(relPath: String) {
        val extra = relPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val allSegments = baseSegments + extra
        if (allSegments.isEmpty()) return

        // 逐级 MKCOL：405/200/201/204/301 均视为目录已就绪（坚果云已存在目录返回 405）
        for (len in 1..allSegments.size) {
            val dirUrl = buildRawUrl(allSegments.take(len), trailingSlash = true)
            val req = Request.Builder()
                .url(dirUrl)
                .header("Authorization", authHeader)
                .method("MKCOL", ByteArray(0).toRequestBody(null))
                .build()
            execute(req) { resp ->
                when (resp.code) {
                    200, 201, 204, 301, 405 -> Unit
                    else -> throw mapHttpError(resp.code, "创建同步目录失败")
                }
            }
        }
    }

    override suspend fun getBytes(relPath: String): ByteArray? {
        val url = buildUrl(relPath)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .get()
            .build()
        return execute(req) { resp ->
            when {
                resp.code == 404 -> null
                resp.isSuccessful -> resp.body?.bytes() ?: ByteArray(0)
                else -> throw mapHttpError(resp.code, "下载失败（$relPath）")
            }
        }
    }

    override suspend fun putBytes(relPath: String, bytes: ByteArray, contentType: String) {
        val url = buildUrl(relPath)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .put(bytes.toRequestBody(contentType.toMediaType()))
            .build()
        execute(req) { resp ->
            if (!resp.isSuccessful && resp.code != 201 && resp.code != 204) {
                throw mapHttpError(resp.code, "上传失败（$relPath）")
            }
        }
    }

    override suspend fun exists(relPath: String): Boolean {
        val url = buildUrl(relPath)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .head()
            .build()
        return execute(req) { resp ->
            when {
                resp.isSuccessful -> true
                resp.code == 404 -> false
                else -> throw mapHttpError(resp.code, "检查远端文件失败（$relPath）")
            }
        }
    }

    override suspend fun delete(relPath: String) {
        val url = buildUrl(relPath)
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authHeader)
            .delete()
            .build()
        execute(req) { resp ->
            if (!resp.isSuccessful && resp.code != 404 && resp.code != 204) {
                throw mapHttpError(resp.code, "删除远端文件失败（$relPath）")
            }
        }
    }

    internal fun buildUrl(relPath: String): HttpUrl {
        val parts = relPath.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val trailingSlash = relPath.isEmpty() || relPath.endsWith("/")
        return buildRawUrl(baseSegments + parts, trailingSlash = trailingSlash)
    }

    private fun buildRawUrl(segments: List<String>, trailingSlash: Boolean): HttpUrl {
        val builder = rootUrl.newBuilder()
        // 清理 rootUrl 原生末尾空段，避免追加空斜杠
        if (rootUrl.pathSegments.lastOrNull() == "") {
            builder.removePathSegment(rootUrl.pathSegments.size - 1)
        }
        for (seg in segments) {
            builder.addPathSegment(seg)
        }
        if (trailingSlash) {
            builder.addPathSegment("")
        }
        return builder.build()
    }

    private suspend fun <T> execute(request: Request, handle: (okhttp3.Response) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                client.newCall(request).execute().use { resp ->
                    handle(resp)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: WebDavException) {
                throw e
            } catch (e: UnknownHostException) {
                throw WebDavException("无法解析服务器域名，请检查网络或服务器地址")
            } catch (e: ConnectException) {
                throw WebDavException("无法连接到 WebDAV 服务器，请检查网络和地址")
            } catch (e: SocketTimeoutException) {
                throw WebDavException("连接 WebDAV 服务器超时，请稍后再试")
            } catch (e: SSLException) {
                throw WebDavException("HTTPS 安全连接建立失败：${e.message ?: "证书异常"}")
            } catch (e: IOException) {
                throw WebDavException("网络读写异常：${e.message ?: e.javaClass.simpleName}")
            }
        }

    private fun mapHttpError(code: Int, action: String): WebDavException {
        val msg = when (code) {
            401, 403 -> "账号或应用密码错误（坚果云请到安全设置生成「应用密码」，不能填登录密码）"
            404 -> "远端路径不存在（404），请检查服务器地址或目录"
            409 -> "远端父目录尚未创建（409），请先点测试连接或重试"
            423 -> "远端文件正在被另一台设备锁定（423），请稍后再试"
            429 -> "请求太频繁（429），坚果云限流中，请等 1 分钟再试"
            507 -> "云盘空间不足（507）"
            else -> "$action（HTTP $code）"
        }
        return WebDavException(msg, httpCode = code)
    }

    companion object {
        val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }
    }
}
