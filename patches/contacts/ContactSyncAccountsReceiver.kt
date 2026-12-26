/*
 * SPDX-License-Identifier: Apache-2.0
 * Adapted from useoxygen/microg-gmscore (Cyclon).
 */
package org.microg.gms.people

import android.accounts.AccountManager
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.os.Bundle
import org.microg.gms.auth.AuthConstants

/** Turns two-way contacts sync on for every Google account. */
class ContactSyncAccountsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf("android.accounts.LOGIN_ACCOUNTS_CHANGED", Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) return
        AccountManager.get(context).getAccountsByType(AuthConstants.DEFAULT_ACCOUNT_TYPE).forEach {
            ContactSyncPreferences(context, it).ensureDefaults()
            ContentResolver.removePeriodicSync(it, ContactSyncPreferences.AUTHORITY, Bundle.EMPTY)
        }
    }
}
