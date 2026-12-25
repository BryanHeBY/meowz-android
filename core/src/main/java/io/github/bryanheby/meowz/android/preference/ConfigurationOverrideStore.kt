package io.github.bryanheby.meowz.android.preference

import io.github.bryanheby.meowz.android.Core
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

/** One file per scope, read fresh in the VPN process. Legacy files migrate on save. */
class ConfigurationOverrideStore(private val directory: File) {
    private fun file(profileId: Long?) = File(directory, profileId?.let { "profile-$it" } ?: "global")

    fun load(profileId: Long? = null): ConfigurationOverride {
        val text = try {
            file(profileId).readText()
        } catch (_: FileNotFoundException) {
            return ConfigurationOverride()
        }
        return ConfigurationOverrideCodec.decode(text)
    }

    fun effective(profileId: Long?): ConfigurationOverride {
        val global = load()
        return if (profileId == null) global else load(profileId).withInherited(global)
    }

    /** Compare only the edited section, then patch it over the latest file. */
    @Synchronized
    fun saveSection(
        profileId: Long?,
        section: OverrideSection,
        expected: ConfigurationOverride,
        draft: ConfigurationOverride,
    ): ConfigurationOverride {
        val latest = load(profileId)
        if (!section.matches(expected, latest)) throw IOException("Configuration override changed while editing")
        return section.patch(latest, draft).also { save(profileId, it) }
    }

    @Synchronized
    fun save(profileId: Long?, override: ConfigurationOverride) {
        ConfigurationOverrideCodec.validate(override)
        val target = file(profileId)
        // Do not replace an unknown or malformed format with a lossy older version.
        if (target.exists()) load(profileId)
        if (override == ConfigurationOverride()) {
            if (!target.delete() && target.exists()) throw IOException("Cannot reset configuration override")
            return
        }
        if (!directory.mkdirs() && !directory.isDirectory) throw IOException("Cannot store configuration override")
        val encoded = ConfigurationOverrideCodec.encode(override)
        val temp = File.createTempFile("override-", ".tmp", directory)
        try {
            temp.writeText(encoded)
            if (!temp.renameTo(target)) throw IOException("Cannot save configuration override")
        } finally {
            temp.delete()
        }
    }

    companion object {
        val default: ConfigurationOverrideStore by lazy {
            ConfigurationOverrideStore(File(Core.deviceStorage.noBackupFilesDir, "configuration_overrides"))
        }
    }
}
