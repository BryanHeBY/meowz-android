package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.Core
import java.io.File
import java.io.IOException

/** Read on each VPN start; UI and :vpn do not share a SharedPreferences cache. */
class TunAddressStore(private val file: File) {
    fun load(): TunAddressPlan = try {
        file.reader().use { reader ->
            val buffer = CharArray(129)
            var length = 0
            while (length < buffer.size) {
                val count = reader.read(buffer, length, buffer.size - length)
                if (count <= 0) break
                length += count
            }
            if (length < buffer.size) {
                val lines = String(buffer, 0, length).removeSuffix("\n").split('\n')
                if (lines.size == 3 && lines[0] == "v1") {
                    TunAddressPlan.parse(lines[1], lines[2]) ?: TunAddressPlan.DEFAULT
                } else TunAddressPlan.DEFAULT
            } else TunAddressPlan.DEFAULT
        }
    } catch (_: IOException) {
        TunAddressPlan.DEFAULT
    }

    @Throws(IOException::class)
    fun save(plan: TunAddressPlan) {
        val destination = file.absoluteFile
        // A distinct file in the same directory avoids stale partial reads or
        // interference between app processes. Android's rename is atomic.
        val tmp = File.createTempFile(".tun-address-", ".tmp", destination.parentFile)
        try {
            val saved = listOf("v1", plan.ipv4Subnet, plan.ipv6Subnet).joinToString("\n", postfix = "\n")
            tmp.outputStream().use {
                it.write(saved.toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (!tmp.renameTo(destination)) throw IOException("Could not replace local TUN address plan")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        val default: TunAddressStore by lazy {
            TunAddressStore(File(Core.deviceStorage.noBackupFilesDir, "tun_address_plan"))
        }
    }
}
