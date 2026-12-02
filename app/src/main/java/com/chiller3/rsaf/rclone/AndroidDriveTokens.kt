// SPDX-License-Identifier: GPL-3.0-only
package com.chiller3.rsaf.rclone

import android.accounts.Account
import android.accounts.AccountManager
import android.content.Context
import com.chiller3.rsaf.binding.rcbridge.RbAndroidAccountTokens
import java.io.IOException
import java.util.concurrent.TimeUnit

class AndroidDriveTokens(context: Context) : RbAndroidAccountTokens {
    private val accounts = AccountManager.get(context.applicationContext)

    override fun token(account: String): String {
        val result = accounts.getAuthToken(Account(account, TYPE), SCOPE, null, false, null, null)
            .getResult(45, TimeUnit.SECONDS)
        return result.getString(AccountManager.KEY_AUTHTOKEN)
            ?: throw IOException("Google account consent required")
    }

    override fun invalidate(token: String) = accounts.invalidateAuthToken(TYPE, token)

    companion object {
        const val TYPE = "com.google"
        const val SCOPE = "oauth2:https://www.googleapis.com/auth/drive"
    }
}
