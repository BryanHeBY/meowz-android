package io.github.bryanheby.meowz.android.repo

import java.security.MessageDigest

/** Compare capture policies inside the same app without sending package lists over Binder. */
fun appPolicyFingerprint(mode: String, packages: Set<String>): String {
    val text = if (mode == "all" || (mode == "exclude" && packages.isEmpty())) "all"
    else mode + "\n" + packages.sorted().joinToString("") { "${it.length}:$it" }
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 255) }
}
