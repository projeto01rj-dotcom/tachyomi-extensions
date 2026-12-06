package eu.kanade.tachiyomi.extension.all.megacompartilhamento

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.lib.archive.ArchiveKind
import eu.kanade.tachiyomi.lib.archive.NaturalOrder
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import keiyoushi.annotation.Source
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class MegaCompartilhamento :
    HttpSource(),
    ConfigurableSource {
    override val supportsLatest = true
    private val json = Json { ignoreUnknownKeys = true }
    private val application: Application by lazy {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as Application
    }
    private val preferences: SharedPreferences by lazy {
        application.getSharedPreferences("source_$id", Context.MODE_PRIVATE)
    }
    private val shareUrl: String
        get() = preferences.getString(PREF_SHARE_LINK, DEFAULT_LINK).orEmpty().trim()
    private val apiHost = "https://g.api.mega.co.nz"
    private val archiveCache by lazy {
        MegaArchiveCache(File(application.cacheDir, "mega-cbz"), ::downloadDecryptedFile)
    }

    override val client: OkHttpClient = network.client.newBuilder()
        .addInterceptor(MegaPageInterceptor(archiveCache))
        .addInterceptor { chain ->
            val request = chain.request()
            val rawKey = request.header(KEY_HEADER)
            val response = chain.proceed(request)
            if (rawKey == null || response.request.url.host != "g.api.mega.co.nz") return@addInterceptor response
            val api = runCatching {
                (json.parseToJsonElement(response.body!!.string()) as JsonArray).first().jsonObject
            }.getOrNull() ?: return@addInterceptor response
            response.close()
            val downloadUrl = api["g"]?.jsonPrimitive?.content ?: return@addInterceptor response
            val download = network.client.newCall(Request.Builder().url(downloadUrl).get().build()).execute()
            val encrypted = download.body!!.bytes()
            download.close()
            response.newBuilder().body(decryptCtr(encrypted, decode(rawKey)).toResponseBody("image/*".toMediaType())).build()
        }
        .build()

    override fun popularMangaRequest(page: Int): Request = megaRequest(listRequest())
    override fun popularMangaParse(response: Response): MangasPage = parseRoot(response)
    override fun latestUpdatesRequest(page: Int): Request = megaRequest(listRequest())
    override fun latestUpdatesParse(response: Response): MangasPage = parseRoot(response)
    override fun searchMangaRequest(page: Int, query: String, filters: FilterList): Request = megaRequest(listRequest())
    override fun searchMangaParse(response: Response): MangasPage = parseRoot(response)

    private fun parseRoot(response: Response): MangasPage {
        val nodes = parseNodes(response)
        val folders = nodes.filter { it.type == 1 }
        val nodeIds = nodes.mapTo(mutableSetOf()) { it.id }
        // The public link points to the file-cloud home. The actual source
        // root is the child folder named "Mangás", whose parent (home) may
        // also be present in the API response. Do not rely only on a missing
        // parent to identify the root, or the catalog becomes empty.
        val mangaRoot = folders.firstOrNull { it.name.normalizedName() == "mangas" }
            ?: folders.firstOrNull { it.parent !in nodeIds }
        val mangas = mangaRoot?.let { root ->
            folders.filter { it.parent == root.id }.map { it.toManga() }
        }.orEmpty().distinctBy(SManga::url)
        return MangasPage(mangas, false)
    }

    override fun mangaDetailsRequest(manga: SManga): Request = megaRequest(listRequest(), manga.url.substringAfter(':'))
    override fun mangaDetailsParse(response: Response): SManga {
        val id = response.request.url.queryParameter("manga") ?: return SManga.create()
        return parseNodes(response).firstOrNull { it.id == id }?.toManga() ?: SManga.create()
    }

    override fun chapterListRequest(manga: SManga): Request = megaRequest(listRequest(), manga.url.substringAfter(':'))
    override fun chapterListParse(response: Response): List<SChapter> {
        val id = response.request.url.queryParameter("manga") ?: return emptyList()
        val nodes = parseNodes(response)
        return nodes.filter { it.parent == id && (it.type == 1 || it.isCbz()) }
            .sortedByDescending { chapterNumber(it.name) }
            .map { node ->
                SChapter.create().apply {
                    url = if (node.isCbz()) "archive:${node.id}!${encode(node.key)}" else "chapter:${node.id}"
                    name = node.name
                    chapter_number = chapterNumber(node.name)
                }
            }
    }

    override fun pageListRequest(chapter: SChapter): Request {
        val value = chapter.url.substringAfter(':')
        return if (chapter.url.startsWith("archive:")) {
            val request = megaRequest(listRequest())
            request.newBuilder()
                .url(request.url.newBuilder().addQueryParameter("archive", value).build())
                .build()
        } else {
            megaRequest(listRequest(), value)
        }
    }
    override fun pageListParse(response: Response): List<Page> {
        response.request.url.queryParameter("archive")?.let { archive ->
            val parts = archive.split('!', limit = 2)
            if (parts.size == 2) {
                val count = archiveCache.pageCount(parts[0], decode(parts[1]))
                return (0 until count).map { index ->
                    Page(index, imageUrl = MegaPageInterceptor.pageUrl(parts[0], parts[1], index).toString())
                }
            }
        }
        val id = response.request.url.queryParameter("manga") ?: return emptyList()
        val nodes = parseNodes(response)
        var index = 0
        return nodes.filter { it.parent == id && it.type == 0 }
            .sortedWith(compareBy(NaturalOrder) { it.name })
            .flatMap { node ->
                if (node.isCbz()) {
                    val count = archiveCache.pageCount(node.id, node.key)
                    (0 until count).map { page ->
                        Page(index++, imageUrl = MegaPageInterceptor.pageUrl(node.id, encode(node.key), page).toString())
                    }
                } else {
                    listOf(Page(index++, imageUrl = "mega://${node.id}!${encode(node.key)}"))
                }
            }
    }

    override fun imageRequest(page: Page): Request {
        val imageUrl = page.imageUrl!!
        if (imageUrl.startsWith("http://mega.local/")) return GET(imageUrl)
        val parts = imageUrl.removePrefix("mega://").split('!', limit = 2)
        return megaRequest(downloadRequest(parts[0]), host = apiHost).newBuilder()
            .header(KEY_HEADER, parts[1])
            .build()
    }

    override fun imageUrlParse(response: Response): String = response.request.url.toString()

    private fun downloadDecryptedFile(id: String, key: ByteArray): ByteArray {
        val request = megaRequest(downloadRequest(id), host = apiHost).newBuilder()
            .header(KEY_HEADER, encode(key))
            .build()
        return client.newCall(request).execute().use { it.body!!.bytes() }
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_SHARE_LINK
            title = "Link compartilhado do MEGA"
            summary = "Cole um link de pasta compartilhada do MEGA e reabra a fonte."
            dialogTitle = title
            setDefaultValue(DEFAULT_LINK)
        }.also(screen::addPreference)
    }

    private fun listRequest(): JsonObject = buildJsonObject {
        put("a", JsonPrimitive("f"))
        put("c", JsonPrimitive(1))
        put("ca", JsonPrimitive(1))
        put("r", JsonPrimitive(1))
    }

    private fun downloadRequest(id: String): JsonObject = buildJsonObject {
        put("a", JsonPrimitive("g"))
        put("g", JsonPrimitive(1))
        put("n", JsonPrimitive(id))
    }

    private fun megaRequest(payload: JsonObject, parent: String? = null, host: String = apiHost): Request {
        val body = buildJsonArray { add(payload) }.toString().toRequestBody("application/json".toMediaType())
        val publicFolder = payload["a"]?.jsonPrimitive?.content in setOf("f", "g")
        val url = "$host/cs?id=${System.currentTimeMillis()}" +
            (if (publicFolder) "&n=${shareParts().first}" else "") +
            (parent?.let { "&manga=$it" } ?: "")
        return POST(url, headers, body)
    }

    private fun parseNodes(response: Response): List<Node> {
        val payload = runCatching { json.parseToJsonElement(response.body!!.string()) }.getOrNull()
        val root = (payload as? JsonArray)?.firstOrNull() as? JsonObject ?: return emptyList()
        val (shareHandle, shareKey) = shareParts()
        val folderKeys = mutableMapOf<String, ByteArray>()
        val nodeArray = root["f"] as? JsonArray ?: return emptyList()
        val pending = nodeArray.mapNotNull { it as? JsonObject }.toMutableList()
        val nodes = mutableListOf<Node>()
        val nodeIds = pending.mapNotNull { it["h"]?.jsonPrimitive?.content }.toSet()

        // MEGA does not guarantee parent-before-child ordering in the API.
        // Resolve the root first and retry descendants after their parent key
        // becomes available, so home -> Mangas -> title -> chapter -> image
        // works regardless of the response order.
        while (pending.isNotEmpty()) {
            var resolvedThisPass = 0
            val iterator = pending.iterator()
            while (iterator.hasNext()) {
                val obj = iterator.next()
                val id = obj["h"]?.jsonPrimitive?.content ?: continue
                val type = obj["t"]?.jsonPrimitive?.int ?: continue
                val parent = obj["p"]?.jsonPrimitive?.content ?: ""
                val keyParts = obj["k"]?.jsonPrimitive?.content
                    ?.split('/')
                    ?.mapNotNull { part -> part.split(':', limit = 2).takeIf { it.size == 2 } }
                    ?: continue
                val sharedKeyPart = keyParts.firstOrNull { it[0] == shareHandle }
                val encryptedNodeKey = sharedKeyPart?.get(1)
                    ?: keyParts.firstOrNull { it[0] == parent }?.get(1)
                    ?: keyParts.lastOrNull()?.get(1)
                    ?: continue
                val attributes = obj["a"]?.jsonPrimitive?.content ?: continue
                val candidateKeys = buildList {
                    add(shareKey)
                    folderKeys[parent]?.let(::add)
                }.distinctBy { it.contentToString() }
                val resolved = candidateKeys.firstNotNullOfOrNull { decryptingKey ->
                    val rawKey = runCatching { decryptKey(decode(encryptedNodeKey), decryptingKey) }.getOrNull()
                        ?: return@firstNotNullOfOrNull null
                    val name = decryptAttributes(decode(attributes), if (type == 0) xorKey(rawKey) else rawKey)
                        ?: return@firstNotNullOfOrNull null
                    rawKey to name
                } ?: continue
                val rawKey = resolved.first
                val name = resolved.second
                if (type == 1) folderKeys[id] = rawKey
                nodes += Node(id, parent, type, name, rawKey)
                iterator.remove()
                resolvedThisPass++
            }
            if (resolvedThisPass == 0) break
        }
        return nodes
    }

    private fun shareParts(): Pair<String, ByteArray> {
        val fragment = shareUrl.substringAfter('#', "")
        val id = Regex("/folder/([A-Za-z0-9_-]+)").find(shareUrl)?.groupValues?.get(1)
            ?: fragment.substringAfter("F!").substringBefore('!')
        val keyText = if ('!' in fragment) fragment.substringAfterLast('!') else fragment
        return id to decode(keyText)
    }

    private fun shareKey(): ByteArray = shareParts().second

    private fun decryptKey(data: ByteArray, key: ByteArray): ByteArray = data.asList().chunked(16).flatMap { aesCbc(it.toByteArray(), key, Cipher.DECRYPT_MODE).asList() }.toByteArray()
    private fun decryptAttributes(data: ByteArray, key: ByteArray): String? = runCatching {
        val plain = aesCbc(data, key, Cipher.DECRYPT_MODE).toString(Charsets.UTF_8).trimEnd('\u0000')
        if (!plain.startsWith("MEGA{")) null else Json.parseToJsonElement(plain.substring(4)).jsonObject["n"]?.jsonPrimitive?.content
    }.getOrNull()

    private fun aesCbc(data: ByteArray, key: ByteArray, mode: Int): ByteArray {
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(mode, SecretKeySpec(key.copyOf(16), "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(data)
    }

    private fun decryptCtr(data: ByteArray, rawKey: ByteArray): ByteArray {
        val iv = ByteArray(16)
        if (rawKey.size >= 24) rawKey.copyInto(iv, destinationOffset = 0, startIndex = 16, endIndex = 24)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(xorKey(rawKey), "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun xorKey(key: ByteArray): ByteArray {
        if (key.size < 32) return key
        return ByteArray(16) { key[it].toInt().xor(key[it + 16].toInt()).toByte() }
    }

    private fun decode(value: String): ByteArray = Base64.decode(value.replace('-', '+').replace('_', '/').padEnd((value.length + 3) / 4 * 4, '='), Base64.DEFAULT)
    private fun encode(value: ByteArray): String = Base64.encodeToString(value, Base64.NO_WRAP or Base64.URL_SAFE)
    private fun chapterNumber(name: String): Float = Regex("(?:chapter|capitulo|capítulo)\\s*([0-9]+(?:\\.[0-9]+)?)", RegexOption.IGNORE_CASE).find(name)?.groupValues?.get(1)?.toFloatOrNull() ?: -1f
    private fun String.normalizedName(): String = java.text.Normalizer
        .normalize(this, java.text.Normalizer.Form.NFD)
        .replace("\\p{Mn}+".toRegex(), "")
        .lowercase()
        .trim()

    private data class Node(val id: String, val parent: String, val type: Int, val name: String, val key: ByteArray) {
        fun isCbz(): Boolean = type == 0 && ArchiveKind.of(name) == ArchiveKind.CBZ

        fun toManga() = SManga.create().apply {
            url = "manga:$id"
            title = name
        }
    }

    companion object {
        private const val DEFAULT_LINK = "https://mega.nz/folder/cFdglQSR#hDL6wCQQhEzDtJxykk55Vg"
        private const val PREF_SHARE_LINK = "share_link"
        private const val KEY_HEADER = "X-Mega-File-Key"
    }
}
