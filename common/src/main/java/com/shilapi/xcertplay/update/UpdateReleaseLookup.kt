package com.shilapi.xcertplay.update

import java.io.IOException
import java.net.URL
import java.net.URLConnection
import org.json.JSONArray
import org.json.JSONObject

internal sealed interface UpdateLookupResult {
    val securityNotice: UpdateSecurityNotice?

    data class Available(
        val release: UpdateRelease,
        override val securityNotice: UpdateSecurityNotice? = null,
    ) : UpdateLookupResult

    data class UpToDate(
        override val securityNotice: UpdateSecurityNotice? = null,
    ) : UpdateLookupResult

    data class ChannelUnavailable(
        override val securityNotice: UpdateSecurityNotice? = null,
    ) : UpdateLookupResult

    data class Blocked(
        override val securityNotice: UpdateSecurityNotice? = null,
    ) : UpdateLookupResult
}

internal object UpdateReleaseLookup {
    fun latest(
        installedVersionCode: Long,
        userAgent: String,
        channel: UpdateChannel,
        openConnection: (URL) -> URLConnection = { it.openConnection() },
        clientId: String? = null,
        securityEvidence: UpdateSecurityEvidence = UpdateSecurityEvidence.OFFICIAL,
        mockResponse: (() -> String?)? = null,
    ): UpdateLookupResult {
        val body = JSONObject().apply {
            put("evidence", JSONObject().apply {
                clientId?.let { put("clientId", it) }
                put("versionCode", installedVersionCode)
                put("trust", securityEvidence.trust.wireName)
                put("reasons", JSONArray(securityEvidence.reasons))
            })
        }.toString()
        val json = mockResponse?.invoke() ?: try {
            UpdateClient.postJson(
                UpdateClient.securityCheckUrl(channel),
                body,
                userAgent,
                openConnection,
            )
        } catch (missingEndpoint: HttpStatusException) {
            // Older deployments do not have the v2 check route yet. Keep updates
            // available during a rolling deployment.
            if (missingEndpoint.statusCode == 404 || missingEndpoint.statusCode == 405) {
                return latestLegacy(
                    installedVersionCode,
                    userAgent,
                    channel,
                    openConnection,
                    clientId,
                )
            }
            throw missingEndpoint
        }
        val response = UpdateSecurityProtocol.parse(json)
            ?: throw IOException("Malformed update security response")
        if (response.blocked) return UpdateLookupResult.Blocked(response.notice)
        val updateJson = response.updateJson
            ?: return UpdateLookupResult.ChannelUnavailable(response.notice)
        val update = runCatching { JSONObject(updateJson) }.getOrNull()
            ?: throw IOException("Malformed update payload")
        if (update.has("updateAvailable") && !update.optBoolean("updateAvailable")) {
            return UpdateLookupResult.ChannelUnavailable(response.notice)
        }
        val release = UpdateCatalog.parse(updateJson)
            ?: throw IOException("Malformed update manifest")
        return if (UpdateVersion.isNewer(release.versionCode, installedVersionCode)) {
            UpdateLookupResult.Available(release, response.notice)
        } else {
            UpdateLookupResult.UpToDate(response.notice)
        }
    }

    private fun latestLegacy(
        installedVersionCode: Long,
        userAgent: String,
        channel: UpdateChannel,
        openConnection: (URL) -> URLConnection,
        clientId: String?,
    ): UpdateLookupResult {
        val json = try {
            UpdateClient.fetchText(
                UpdateClient.releasesUrl(channel, clientId),
                "application/json",
                userAgent,
                openConnection,
            )
        } catch (notFound: HttpStatusException) {
            if (notFound.statusCode == 404) return UpdateLookupResult.ChannelUnavailable()
            throw notFound
        }
        val release = UpdateCatalog.parse(json) ?: throw IOException("Malformed update manifest")
        return if (UpdateVersion.isNewer(release.versionCode, installedVersionCode)) {
            UpdateLookupResult.Available(release)
        } else {
            UpdateLookupResult.UpToDate()
        }
    }
}
