package io.github.bryanheby.meowz.android.bg

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.ErrnoException
import android.system.OsConstants
import java.io.Closeable
import java.io.File

/** App-owned directory FD. There is no identity path in a RustTier request. */
internal class RustTierPrivateNamespace private constructor(
    private val directory: ParcelFileDescriptor,
) : Closeable {
    val fd: Int get() = directory.fd

    override fun close() = directory.close()

    companion object {
        private const val AUTHORITATIVE_LEAF = "rusttier-private-v1"

        fun authorityDirectory(noBackup: File): File {
            // Android 16 supplies no_backup as 0771. Do not change system
            // directory permissions or admit its group-writable store as
            // RustTier's authority. Both processes use one separate 0700 child.
            val root = File(noBackup, AUTHORITATIVE_LEAF)
            try {
                Os.mkdir(root.absolutePath, 0x1c0)
            } catch (e: ErrnoException) {
                if (e.errno != OsConstants.EEXIST) throw e
            }
            val stat = Os.lstat(root.absolutePath)
            check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid() &&
                stat.st_mode and 0x1ff == 0x1c0) { "RustTier private authority directory is unsafe" }
            return root
        }

        @android.annotation.SuppressLint("NewApi") // Explicit API 27 guard precedes the flag read.
        fun open(root: File): RustTierPrivateNamespace {
            if (Build.VERSION.SDK_INT < 27) error("RustTier owner descriptor requires Android API 27")
            // root is selected by the app from Context.noBackupFilesDir, not
            // from a serialized plan, profile or deep link. Keep the opened
            // inode and hand it to native for fixed-name openat operations.
            val fd = Os.open(root.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK or
                OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            try {
                val stat = Os.fstat(fd)
                check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid() &&
                    stat.st_mode and 0x12 == 0) { "RustTier owner directory is not app-private" }
                return RustTierPrivateNamespace(ParcelFileDescriptor.dup(fd))
            } finally {
                Os.close(fd)
            }
        }
    }
}
