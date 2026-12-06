package eu.kanade.tachiyomi.extension.all.megacompartilhamento

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

class MegaPageInterceptor(private val archives: MegaArchiveCache) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != HOST) return chain.proceed(request)

        val segments = request.url.pathSegments
        if (segments.size < 3 || segments[0] != "cbz") return chain.proceed(request)
        val id = segments[1]
        val index = segments[2].toIntOrNull() ?: return chain.proceed(request)
        val key = request.url.queryParameter("key") ?: return chain.proceed(request)
        val (bytes, mime) = archives.page(id, decodeKey(key), index)

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody(mime.toMediaType()))
            .build()
    }

    companion object {
        private const val HOST = "mega.local"

        fun pageUrl(id: String, key: String, index: Int) =
            "http://$HOST/cbz/$id/$index".toHttpUrl().newBuilder()
                .addQueryParameter("key", key)
                .build()

        private fun decodeKey(value: String): ByteArray =
            android.util.Base64.decode(
                value.replace('-', '+').replace('_', '/').padEnd((value.length + 3) / 4 * 4, '='),
                android.util.Base64.DEFAULT,
            )
    }
}
