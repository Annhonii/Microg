/*
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from useoxygen/microg-gmscore (Cyclon).
 */
package org.microg.gms.people

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.AuthenticatorException
import android.app.Service
import android.content.AbstractThreadedSyncAdapter
import android.content.ContentProviderClient
import android.content.Context
import android.content.Intent
import android.content.SyncResult
import android.os.Bundle
import android.provider.ContactsContract
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.microg.gms.auth.AuthRequest
import org.microg.gms.common.Constants
import org.microg.gms.people.sync.*
import java.io.IOException
import java.util.concurrent.TimeUnit

class ContactSyncService : Service() {
    private val adapter by lazy {
        object : AbstractThreadedSyncAdapter(this, true) {
            override fun onPerformSync(account: Account, extras: Bundle, authority: String,
                                       provider: ContentProviderClient, result: SyncResult) {
                val prefs = ContactSyncPreferences(this@ContactSyncService, account)
                prefs.ensureDefaults()
                val lock = ContactSyncLock.of(account)
                lock.lock()
                try {
                    if (prefs.mode != SyncMode.OFF) performLocked(account, extras, provider, result, prefs)
                } finally {
                    lock.unlock()
                }
            }
        }
    }

    override fun onBind(intent: Intent) = adapter.syncAdapterBinder

    private fun performLocked(account: Account, extras: Bundle, provider: ContentProviderClient,
                              result: SyncResult, prefs: ContactSyncPreferences) {
        val client = PrivatePeopleContext.fromGmsVersionCode(Constants.GMS_VERSION_CODE)
        if (prefs.blockedClientContext == client.binding) {
            prefs.status = "needs_update"
            return
        }
        var stage = "prepare"
        val diagnostics = SyncDiagnostics()
        try {
            if (LocalUploadSync.isLocalUpload(extras)) {
                val decision = LocalUploadSync(provider, account, prefs).decide(deviceContactsToMove = { false })
                if (decision.holdUntilMillis > 0L) {
                    result.delayUntil = maxOf(result.delayUntil, (decision.holdUntilMillis + 999) / 1000)
                }
                if (decision.syncWhenHoldEnds) result.fullSyncRequested = true
                if (decision.action != LocalUploadSync.Action.RUN) return
            }
            val mode = prefs.mode
            if (!AndroidContactStore(provider, account, prefs, backendOwner = PrivatePeopleApi.OWNER,
                    checkpointBinding = client.binding).preparePrivateSync()) {
                prefs.status = "needs_review"
                return
            }
            stage = "authorization"
            val token = contactsToken(this, account, mode)
            val currentMode = { if (prefs.mode == mode) mode else SyncMode.OFF }
            val api = contactsApi(token, client, diagnostics) { currentMode() == SyncMode.TWO_WAY }

            val contactFloor = lastId(provider, ContactsContract.RawContacts.CONTENT_URI)
            val groupFloor = lastId(provider, ContactsContract.Groups.CONTENT_URI)
            prefs.initializePrivateFloors(contactFloor, groupFloor)

            stage = "groups"
            val groups = AndroidGroupStore(provider, account, prefs, PrivatePeopleApi.OWNER, client.binding, deferCheckpoint = true)
            groups.initialize()
            val groupReport = GroupsSync(api, groups, diagnostics, currentMode).sync()

            stage = "contacts"
            val store = AndroidContactStore(provider, account, prefs, groups, api, PrivatePeopleApi.OWNER, client.binding, deferCheckpoint = true)
            store.configureMode()
            store.clearUnchangedDirty()
            val contactReport = ContactsSync(api, store, diagnostics, currentMode).sync()

            stage = "photos"
            val photoReport = if (groupReport.skipped > 0 || contactReport.skipped > 0) SyncReport(0, 0, 0, 0)
            else PhotosSync(api, api, store, diagnostics = diagnostics, mode = currentMode).sync()

            val report = groupReport + contactReport + photoReport
            Log.i(TAG, "downloaded=${report.downloaded} uploaded=${report.uploaded} conflicts=${report.conflicts} skipped=${report.skipped}")
            result.stats.numEntries += report.downloaded
            result.stats.numUpdates += report.uploaded
            prefs.status = when {
                report.skipped > 0 || report.partialFailure -> "partial"
                report.uncertain > 0 -> "uncertain"
                report.conflicts > 0 -> "conflict"
                else -> "success"
            }
            prefs.diagnostic = if (report.skipped > 0 || report.partialFailure) diagnostics.summary("partial") else ""

            stage = "commit"
            if (report.conflicts == 0 && report.uncertain == 0 && report.skipped == 0 && !report.partialFailure && currentMode() != SyncMode.OFF) {
                store.commitCheckpoint()
                groups.commitCheckpoint()
                prefs.lastSuccess = System.currentTimeMillis()
            }
            if (LocalUploadSync.isLocalUpload(extras) && LocalUploadSync(provider, account, prefs).hasLocalChanges()) {
                result.fullSyncRequested = true
            }
        } catch (e: PeopleClientUpdateRequired) {
            prefs.status = "needs_update"
            prefs.blockedClientContext = client.binding
        } catch (e: ApiException) {
            prefs.status = if (e.status == 401 || e.status == 403) "authorization" else "network"
            prefs.diagnostic = "stage=$stage http=${e.status}"
            if (e.status == 401 || e.status == 403) result.stats.numAuthExceptions++ else result.stats.numIoExceptions++
            Log.w(TAG, prefs.diagnostic)
        } catch (e: AuthenticatorException) {
            prefs.status = "authorization"
            prefs.diagnostic = "stage=$stage no token"
            result.stats.numAuthExceptions++
        } catch (e: IOException) {
            prefs.status = "network"
            prefs.diagnostic = "stage=$stage ${e.javaClass.simpleName}: ${e.message?.take(80)}"
            result.stats.numIoExceptions++
            Log.w(TAG, prefs.diagnostic)
        } catch (e: Exception) {
            prefs.status = "local"
            prefs.diagnostic = "stage=$stage ${e.javaClass.simpleName}"
            result.stats.numParseExceptions++
            Log.w(TAG, prefs.diagnostic, e)
        }
    }

    private fun lastId(provider: ContentProviderClient, uri: android.net.Uri): Long =
        provider.query(uri, arrayOf("_id"), null, null, "_id DESC")!!.use { if (it.moveToFirst()) it.getLong(0) else 0L }

    /** Same request identity microG already uses for its own account requests. */
    private fun contactsToken(context: Context, account: Account, mode: SyncMode): String {
        val scope = if (mode == SyncMode.TWO_WAY) PrivatePeopleScope.READWRITE.scope else PrivatePeopleScope.READONLY.scope
        val master = AccountManager.get(context).getPassword(account) ?: throw AuthenticatorException("No master token")
        val response = AuthRequest().fromContext(context)
            .appIsGms()
            .callerIsGms()
            .service("oauth2:$scope")
            .email(account.name)
            .token(master)
            .systemPartition(true)
            .hasPermission(true)
            .getResponse()
        return response.auth?.takeIf { it.isNotBlank() } ?: throw AuthenticatorException("No contacts token")
    }

    private fun contactsApi(token: String, client: PrivatePeopleContext, diagnostics: SyncDiagnostics,
                            canUpload: () -> Boolean): PrivatePeopleApi {
        val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).build()
        val transport = HttpTransport { method, url, body ->
            require(url.startsWith(PrivatePeopleApi.ORIGIN))
            val request = Request.Builder().url(url).header("Authorization", "Bearer $token")
                .method(method, body?.toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                val out = java.io.ByteArrayOutputStream()
                response.body?.byteStream()?.use { input ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (out.size() + count > 16 * 1024 * 1024) throw IOException("Contacts response too large")
                        out.write(buffer, 0, count)
                    }
                }
                HttpReply(response.code, out.toString("UTF-8"), response.header("Retry-After")?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
            }
        }
        return PrivatePeopleApi(transport, client, canUpload, "${android.os.Build.MANUFACTURER} - ${android.os.Build.MODEL}", diagnostics)
    }

    private companion object {
        const val TAG = "GmsContactSync"
    }
}
