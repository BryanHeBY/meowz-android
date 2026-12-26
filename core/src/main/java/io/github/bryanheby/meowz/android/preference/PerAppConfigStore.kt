package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.Core
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.io.FileNotFoundException
import java.security.MessageDigest

/**
 * The UI and :vpn serialize migration and replacement on the same file lock.
 * The first byte of that lock records that the file is authoritative. A lost
 * file must never re-enable a stale, possibly empty SharedPreferences mirror.
 */
class PerAppConfigStore(private val file: File) {
    data class Stored(val mode: String, val packages: Set<String>)

    private fun <T> locked(action: (RandomAccessFile) -> T): T = synchronized(writes) {
        RandomAccessFile(File(file.path + ".lock"), "rw").use { lock ->
            lock.channel.lock().use { action(lock) }
        }
    }

    private fun read(lock: RandomAccessFile): Stored? {
        val text = try {
            file.readText()
        } catch (missing: FileNotFoundException) {
            if (lock.length() != 0L || file.absoluteFile.parentFile?.list()?.contains(file.name) != false) {
                throw IOException("Cannot read saved app rules", missing)
            }
            return null
        }
        // The old wire format allowed a mode-only explicit clear. Frame new
        // records so truncating a restricted list to its mode cannot clear it.
        val body = if (text.startsWith("v2:")) {
            val body = text.substringAfter('\n', "")
            if (text.substringBefore('\n') != header(body)) throw IOException("Damaged app rules")
            body
        } else {
            if (lock.length() != 0L) throw IOException("Missing app rule header")
            text
        }
        if (body.isEmpty()) throw IOException("Empty app rules")
        val lines = body.split('\n')
        return Stored(lines.first(), lines.drop(1).toSet())
    }

    /** Only a confirmed first-use absence returns null. */
    fun load(): Stored? = locked(::read)

    internal fun loadProxy(legacy: () -> Stored?): Stored? = locked { lock ->
        val stored = read(lock) ?: legacy() ?: return@locked null
        validateProxy(stored)
        if (lock.length() == 0L) write(lock, stored)
        stored
    }

    private fun validateProxy(stored: Stored) {
        if (stored.mode !in setOf("proxy", "bypass") || stored.packages.any { !packageName.matches(it) }) {
            throw IOException("Invalid proxy app rules")
        }
    }

    fun save(mode: String, packages: Set<String>) = locked { lock ->
        val stored = Stored(mode, packages)
        if (mode == "proxy" || mode == "bypass") validateProxy(stored)
        write(lock, stored)
    }

    private fun header(body: String) =
        "v2:" + MessageDigest.getInstance("SHA-256").digest(body.toByteArray()).toHexString()

    private fun write(lock: RandomAccessFile, stored: Stored) {
        val tmpFile = File(file.path + ".tmp")
        val body = (listOf(stored.mode) + stored.packages).joinToString("\n")
        try {
            tmpFile.outputStream().use {
                it.write((header(body) + "\n" + body).toByteArray())
                it.fd.sync()
            }
            if (!tmpFile.renameTo(file)) throw IOException("Cannot replace app rules")
            if (lock.length() == 0L) {
                lock.write(1)
                lock.fd.sync()
            }
        } finally {
            if (tmpFile.isFile) tmpFile.delete()
        }
    }

    companion object {
        private val writes = Any()
        private val packageName = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*")

        val default: PerAppConfigStore by lazy {
            PerAppConfigStore(File(Core.deviceStorage.noBackupFilesDir, "per_app"))
        }
    }
}
