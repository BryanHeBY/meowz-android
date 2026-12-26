package io.github.bryanheby.meowz.android.repo

import io.github.bryanheby.meowz.android.contract.ProfileActivation
import io.github.bryanheby.meowz.android.contract.ProfileRecord
import io.github.bryanheby.meowz.android.database.toRecord
import io.github.bryanheby.meowz.android.core.MeowzAndroidCore
import io.github.bryanheby.meowz.android.database.ClashProfile
import io.github.bryanheby.meowz.android.database.PrivateDatabase
import io.github.bryanheby.meowz.android.database.storeFetched
import io.github.bryanheby.meowz.android.preference.DnsWireOverride
import io.github.bryanheby.meowz.android.preference.DnsSettings
import io.github.bryanheby.meowz.android.subscription.SubscriptionService
import io.github.bryanheby.meowz.android.vpn.ConfigReloader
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Profile and subscription CRUD for the UI.
 *
 * The database is still built with `allowMainThreadQueries()` because
 * `BaseService` reads the selected profile synchronously on the service's main
 * thread. UI code must not rely on that — everything here hops to IO.
 *
 * Writes that can change what the engine runs go through
 * [ConfigReloader.applying], so a connected VPN picks them up.
 */
internal fun ClashProfile?.sameDownloadState(expected: ClashProfile): Boolean =
    this != null && id == expected.id && revision == expected.revision && url == expected.url && lastUpdated == expected.lastUpdated &&
        yamlContent == expected.yamlContent && yamlBackup == expected.yamlBackup && userInfo == expected.userInfo

class ProfileRepository(
    private val reloader: ConfigReloader = ConfigReloader.default,
) {

    private val dao get() = PrivateDatabase.profileDao

    fun observeAll(): Flow<List<ClashProfile>> = dao.observeAll()

    fun observeSelected(): Flow<ClashProfile?> = dao.observeSelected()

    suspend fun getAll(): List<ClashProfile> = withContext(Dispatchers.IO) { dao.getAll() }

    suspend fun getById(id: Long): ClashProfile? = withContext(Dispatchers.IO) { dao.getById(id) }

    suspend fun getSelected(): ClashProfile? = withContext(Dispatchers.IO) { dao.getSelected() }

    suspend fun select(id: Long) = withContext(Dispatchers.IO) {
        reloader.applying { dao.select(id) }
    }

    suspend fun add(name: String, url: String): ClashProfile =
        SubscriptionService.addSubscription(name, url)

    suspend fun addLocal(name: String, yamlContent: String): ClashProfile =
        SubscriptionService.addLocal(name, yamlContent)

    /**
     * Copies [id]'s config into a new local profile named [name]: the YAML
     * only, not the URL, plan figures or selection, so the copy is the user's
     * to edit while the original keeps following its provider. Null when the
     * source is gone or has no config to copy.
     */
    suspend fun duplicate(id: Long, name: String): ClashProfile? {
        val source = getById(id)?.takeIf { it.yamlContent.isNotEmpty() } ?: return null
        return SubscriptionService.addLocal(name, source.yamlContent)
    }

    /**
     * Renames/re-points a subscription and immediately re-fetches it. A local
     * profile (empty [url]) is only renamed.
     */
    suspend fun update(id: Long, name: String, url: String) = withContext(Dispatchers.IO) {
        reloader.applying {
            val existing = dao.getById(id) ?: return@applying
            val fetched = url.takeIf(String::isNotEmpty)?.let {
                SubscriptionService.fetchValidatedSubscription(existing.copy(name = name, url = it))
            }
            PrivateDatabase.withProfileTransaction {
                val current = dao.getById(id) ?: return@withProfileTransaction
                if (current.name != existing.name || !current.sameDownloadState(existing)) {
                    throw IOException("The subscription changed while it was downloading.")
                }
                dao.updateSource(id, name, url)
                if (fetched != null) dao.storeFetched(fetched)
            }
        }
    }

    /** Stores the background refresh schedule. Unlike [update], no re-fetch. */
    suspend fun setAutoUpdate(id: Long, enabled: Boolean, intervalHours: Int) = withContext(Dispatchers.IO) {
        dao.updateAutoUpdate(id, enabled, intervalHours)
    }

    suspend fun delete(id: Long) = withContext(Dispatchers.IO) {
        dao.getById(id)?.let(dao::delete)
    }

    /**
     * Re-downloads a subscription. With [onlyIfUnedited] a config the user
     * edits while the fetch runs is kept and the download dropped: background
     * updates must not discard edits, while a manual refresh asks to overwrite.
     */
    suspend fun refresh(id: Long, onlyIfUnedited: Boolean = false): SubscriptionRefresh = withContext(Dispatchers.IO) {
        reloader.applying {
            val profile = dao.getById(id) ?: return@applying SubscriptionRefresh.Removed
            if (profile.url.isEmpty()) return@applying SubscriptionRefresh.Local
            if (onlyIfUnedited && (!profile.autoUpdate || profile.yamlContent != profile.yamlBackup)) {
                return@applying SubscriptionRefresh.Skipped
            }
            val fetched = SubscriptionService.fetchValidatedSubscription(profile)
            PrivateDatabase.withProfileTransaction {
                val current = dao.getById(id) ?: return@withProfileTransaction SubscriptionRefresh.Removed
                if (onlyIfUnedited && (!current.autoUpdate || current.yamlContent != current.yamlBackup)) {
                    return@withProfileTransaction SubscriptionRefresh.Skipped
                }
                // Re-read within Room's write transaction. An older completion
                // cannot replace new source data, the current body or its backup.
                if (!current.sameDownloadState(profile)) return@withProfileTransaction SubscriptionRefresh.Superseded
                if (dao.storeFetched(fetched, onlyIfUnedited) == 1) SubscriptionRefresh.Updated
                else SubscriptionRefresh.Skipped
            }
        }
    }

    suspend fun updateYaml(expected: ProfileRecord, yaml: String): ProfileRecord =
        commitYaml(expected, yaml) { dao.updateYamlContent(expected.id, yaml, expected.revision) }

    suspend fun revertYaml(expected: ProfileRecord): ProfileRecord =
        commitYaml(expected, expected.yamlBackup) { dao.revertYamlContent(expected.id, expected.revision) }

    private suspend fun commitYaml(expected: ProfileRecord, yaml: String, write: () -> Int): ProfileRecord =
        withContext(Dispatchers.IO) {
            reloader.applying {
                PrivateDatabase.withProfileTransaction {
                    val current = dao.getById(expected.id)
                    if (current == null || current.url != expected.url || current.yamlContent != expected.yamlContent ||
                        current.yamlBackup != expected.yamlBackup || write() != 1
                    ) throw IOException("Profile changed or unavailable. Reopen it before saving.")
                    dao.getById(expected.id)?.takeIf { it.yamlContent == yaml }?.toRecord()
                        ?: throw IOException("Could not verify the saved profile.")
                }
            }
        }

    suspend fun recordAppliedSubscription(profile: ClashProfile): Boolean = withContext(Dispatchers.IO) {
        profile.url.isEmpty() || dao.recordAppliedYaml(profile.id, profile.yamlContent) == 1
    }

    suspend fun recordRejectedSubscription(refused: ClashProfile, startupFailed: Boolean = false) =
        withContext(Dispatchers.IO) { markRejected(refused, startupFailed) }

    private fun markRejected(refused: ClashProfile, startupFailed: Boolean): Boolean =
        dao.markRejected(
            refused.id, refused.revision, refused.url, refused.yamlContent,
            if (startupFailed) ProfileActivation.StartFailed else ProfileActivation.ValidationRejected,
        ) == 1

    suspend fun restoreAppliedSubscription(
        refused: ClashProfile,
        startupFailed: Boolean = false,
    ): ClashProfile? = restoreSubscription(refused, null, startupFailed)

    suspend fun restoreRefusedFetch(
        refused: ClashProfile,
        running: ClashProfile,
        startupFailed: Boolean = false,
    ): Boolean = restoreSubscription(refused, running, startupFailed) != null

    private suspend fun restoreSubscription(
        refused: ClashProfile,
        running: ClashProfile?,
        startupFailed: Boolean,
    ): ClashProfile? = withContext(Dispatchers.IO) {
        PrivateDatabase.withProfileTransaction {
            // Never copy another profile's body or its source into the refused record.
            if (running != null && (running.id != refused.id || running.url.isEmpty())) {
                markRejected(refused, startupFailed)
                return@withProfileTransaction null
            }
            val restored = dao.restoreAppliedYaml(
                refused.id, refused.url, refused.yamlContent, running?.yamlContent ?: refused.appliedYaml,
                refused.revision,
                if (startupFailed) ProfileActivation.RestoredAfterStartFailure else ProfileActivation.RestoredAfterRejection,
                running = running != null,
            )
            if (restored != 1) {
                markRejected(refused, startupFailed)
                return@withProfileTransaction null
            }
            dao.getById(refused.id)
        }
    }

    suspend fun saveSelectedProxy(id: Long, proxyName: String, isCurrent: () -> Boolean) =
        withContext(Dispatchers.IO) {
            if (isCurrent()) dao.updateSelectedProxy(id, proxyName)
        }
}

/**
 * Validates a Clash config through the Rust engine — the UI never parses YAML
 * itself, so the editor and the engine can never disagree.
 *
 * Safe to call in the UI process: it is a pure function over the passed text.
 * It does require `MeowzAndroidInstance.prepareEngineHome` to have run, so GeoIP-backed
 * rules resolve.
 */
class ConfigValidator {
    /** Returns null when the config is valid, or the engine's error message. */
    suspend fun validate(
        yaml: String,
        dns: DnsSettings = DnsSettings(),
        wireOverride: DnsWireOverride = DnsWireOverride(),
    ): String? = withContext(Dispatchers.IO) {
        // The native call reports a status code; the message lives in a
        // separate last-error slot.
        if (MeowzAndroidCore.nativeValidateConfig(yaml, dns.encode(), wireOverride.wire()) == 0) null else MeowzAndroidCore.nativeGetLastError()
    }

    suspend fun validateStructure(yaml: String): String? = withContext(Dispatchers.IO) {
        if (MeowzAndroidCore.nativeValidateProfileStructure(yaml) != 0) {
            "The configuration could not be parsed."
        } else {
            InlineProxyEndpointAdmission.error(yaml)
        }
    }
}
