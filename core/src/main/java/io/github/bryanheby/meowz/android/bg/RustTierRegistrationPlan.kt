package io.github.bryanheby.meowz.android.bg

import org.json.JSONArray
import org.json.JSONObject

/** Production-format plan, not an authorization token. Native resolves the consent separately. */
internal fun RustTierColdStart.Prepared.registrationPlan(): String =
    JSONObject()
        .put("version", 1)
        .put("selection_generation", grant.generation)
        .put("profiles", JSONArray().put(
            JSONObject()
                .put("id", grant.network)
                .put("allowManaged", true)
                .put("allowGlobal", false)
                .put("allowDefaultRoute", false)
                .put("allowDns", false)
                .put("privatePrefixes", JSONArray(grant.scopes)),
        ))
        .put("conflicts", JSONArray())
        .put("underlay_epoch", wireEpoch)
        // Dual-stack underlay supports signed IPv4 and IPv6 Moon endpoints;
        // the virtual network grant remains single RFC1918 IPv4.
        .put("local", "[::]:0")
        .toString()
