// SPDX-License-Identifier: GPL-3.0-only
package com.chiller3.rsaf.settings

import android.accounts.Account
import android.accounts.AccountManager
import android.accounts.OperationCanceledException
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.chiller3.rsaf.BaseActivity
import com.chiller3.rsaf.rclone.AndroidDriveTokens
import com.chiller3.rsaf.rclone.RcloneConfig
import com.chiller3.rsaf.rclone.RcloneProvider
import com.chiller3.rsaf.rclone.RcloneRpc
import com.chiller3.rsaf.ui.AppScreen
import com.chiller3.rsaf.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal fun driveAuthorizationError(error: Exception): String {
    // The authenticator can include account identifiers in its message. Only use fixed UI text.
    val causes = generateSequence<Throwable>(error) { it.cause }.take(6).toList()
    if (causes.any { it.message?.contains("UNREGISTERED_ON_API_CONSOLE", ignoreCase = true) == true }) {
        return "Google does not recognize this signed app. Register an Android OAuth client with the exact package and SHA-1 in app registration, then try again."
    }
    if (causes.any { it is OperationCanceledException }) return "Google authorization was canceled."
    if (causes.any { it is IOException }) return "Could not reach Google. Check your connection and try again."
    return "Google could not authorize this app. Check the Android OAuth client and signing SHA-1 in app registration. If your project is in Testing, add your account under Audience → Test users."
}

class AndroidDriveActivity : BaseActivity() {
    @Composable
    override fun ActivityContent() {
        val scope = rememberCoroutineScope()
        var remote by rememberSaveable { mutableStateOf("Drive") }
        var folder by rememberSaveable { mutableStateOf("") }
        var status by rememberSaveable { mutableStateOf("") }
        var waiting by remember { mutableStateOf(false) }
        var showRegistration by rememberSaveable { mutableStateOf(false) }
        val fingerprint = remember {
            val info = packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            val cert = info.signingInfo!!.apkContentsSigners.first()
            MessageDigest.getInstance("SHA-1").digest(cert.toByteArray()).joinToString(":") { "%02X".format(it) }
        }
        val chooser = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { reply ->
            val accountName = reply.data?.getStringExtra(AccountManager.KEY_ACCOUNT_NAME)
            if (reply.resultCode == RESULT_OK && !accountName.isNullOrBlank() &&
                reply.data?.getStringExtra(AccountManager.KEY_ACCOUNT_TYPE) == AndroidDriveTokens.TYPE) {
                waiting = true
                scope.launch {
                    try {
                        val account = Account(accountName, AndroidDriveTokens.TYPE)
                        val accounts = AccountManager.get(this@AndroidDriveActivity)
                        val name = remote.trim()
                        val folderId = folder.trim()
                        withContext(Dispatchers.IO) {
                            RcloneConfig.checkName(name)
                            val existing = RcloneRpc.remoteConfigsRaw[name]
                            require(existing == null || (existing["rsaf_android_account"] == accountName &&
                                existing["root_folder_id"].orEmpty() == folderId)) {
                                "That remote name is already in use. Choose another name."
                            }
                            val bundle = accounts.getAuthToken(account, AndroidDriveTokens.SCOPE, null,
                                this@AndroidDriveActivity, null, null).getResult(3, TimeUnit.MINUTES)
                            check(!bundle.getString(AccountManager.KEY_AUTHTOKEN).isNullOrBlank()) {
                                "Google did not grant Drive access."
                            }
                            if (existing == null) RcloneConfig.createAndroidDrive(name, accountName, folderId)
                        }
                        RcloneProvider.notifyRootsChanged(this@AndroidDriveActivity)
                        setResult(RESULT_OK)
                        finish()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: IllegalArgumentException) {
                        status = "Check the remote name, folder ID and existing remotes."
                    } catch (e: Exception) {
                        status = driveAuthorizationError(e)
                        if (e !is OperationCanceledException) showRegistration = true
                    } finally {
                        waiting = false
                    }
                }
            }
        }
        AppTheme {
            AppScreen(title = { Text("Connect Google Drive") }, onBack = { finish() }) { screen ->
                Column(Modifier.padding(screen.contentPadding).verticalScroll(rememberScrollState())
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(remote, { remote = it }, label = { Text("Remote name") },
                        singleLine = true, enabled = !waiting)
                    OutlinedTextField(folder, { folder = it }, label = { Text("Drive folder ID (optional)") },
                        supportingText = { Text("Use the ID after /folders/ in a Drive folder URL. Leave empty for My Drive.") },
                        singleLine = true, enabled = !waiting)
                    Text("Google grants read and write access to existing Drive files. The folder ID limits the tree shared by this remote.")
                    Button(enabled = !waiting && remote.isNotBlank() &&
                        (folder.isBlank() || folder.trim().matches(Regex("[A-Za-z0-9_-]+"))), onClick = {
                        try {
                            chooser.launch(AccountManager.newChooseAccountIntent(null, null,
                                arrayOf(AndroidDriveTokens.TYPE), null, null, null, null))
                        } catch (_: android.content.ActivityNotFoundException) {
                            status = "Google account selection is unavailable on this device. Import a desktop rclone configuration in Settings."
                        }
                    }) { Text(if (waiting) "Waiting for Google" else "Choose Google account") }
                    if (status.isNotEmpty()) Text(status)
                    TextButton(onClick = { showRegistration = !showRegistration }) {
                        Text(if (showRegistration) "Hide app registration" else "Set up this signed APK")
                    }
                    if (showRegistration) {
                        Text("For your own account, use Google’s one-time Personal mode setup. Choose Android and enter the package name and SHA-1 below. For a shared release, register the Android client in your project.")
                        SelectionContainer { Text(packageName + "\nSHA-1  " + fingerprint) }
                        for ((label, link) in listOf(
                            "Personal mode setup" to "https://console.cloud.google.com/auth/overview/personal",
                            "Enable the Drive API" to "https://console.cloud.google.com/apis/library/drive.googleapis.com",
                            "Manage OAuth clients" to "https://console.cloud.google.com/auth/clients",
                        )) {
                            TextButton(onClick = {
                                try {
                                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
                                } catch (_: ActivityNotFoundException) {
                                    status = "Open Google Cloud Console in a browser and select your project."
                                }
                            }) { Text(label) }
                        }
                    }
                }
            }
        }
    }
}
