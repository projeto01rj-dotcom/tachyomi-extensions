package eu.kanade.tachiyomi.extension.all.megacompartilhamento

import eu.kanade.tachiyomi.lib.archive.ArchiveKind
import eu.kanade.tachiyomi.lib.archive.ArchiveReader
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/** Cache local dos CBZ do MEGA. O Mihon solicita cada página separadamente. */
class MegaArchiveCache(
    private val directory: File,
    private val download: (id: String, key: ByteArray) -> ByteArray,
) {
    private val reader = ArchiveReader({ 1600 })
    private val locks = ConcurrentHashMap<String, Any>()

    fun pageCount(id: String, key: ByteArray): Int = reader.pageCount(ArchiveKind.CBZ, file(id, key))

    fun page(id: String, key: ByteArray, index: Int): Pair<ByteArray, String> =
        reader.page(ArchiveKind.CBZ, file(id, key), index)

    private fun file(id: String, key: ByteArray): File {
        val target = File(directory, id)
        synchronized(locks.getOrPut(id) { Any() }) {
            if (target.exists() && target.length() > 0) return target
            directory.mkdirs()
            val partial = File(directory, "$id.part")
            partial.outputStream().use { it.write(download(id, key)) }
            if (!partial.renameTo(target)) {
                throw IOException("Não foi possível guardar o CBZ do MEGA")
            }
            return target
        }
    }
}
