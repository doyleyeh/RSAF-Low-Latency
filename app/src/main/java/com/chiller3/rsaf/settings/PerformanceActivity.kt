/* SPDX-License-Identifier: GPL-3.0-only */
package com.chiller3.rsaf.settings

import android.text.format.Formatter
import android.system.ErrnoException
import android.system.OsConstants
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.chiller3.rsaf.BaseActivity
import com.chiller3.rsaf.BuildConfig
import com.chiller3.rsaf.binding.rcbridge.RbError
import com.chiller3.rsaf.extension.toException
import com.chiller3.rsaf.R
import com.chiller3.rsaf.binding.rcbridge.Rcbridge
import com.chiller3.rsaf.rclone.CoverSyncJob
import com.chiller3.rsaf.rclone.DirectMediaThumbnailSource
import com.chiller3.rsaf.rclone.DriveCoverSource
import com.chiller3.rsaf.rclone.OfflineCovers
import com.chiller3.rsaf.rclone.PerformanceController
import com.chiller3.rsaf.rclone.PerformanceField
import com.chiller3.rsaf.rclone.PerformanceOptions
import com.chiller3.rsaf.rclone.PerformanceProfile
import com.chiller3.rsaf.rclone.RemoteDocuments
import com.chiller3.rsaf.rclone.ReaderBackupFolders
import com.chiller3.rsaf.rclone.ThumbnailCache
import com.chiller3.rsaf.rclone.ThumbnailPrewarmJob
import com.chiller3.rsaf.rclone.ThumbnailPrewarmStatus
import com.chiller3.rsaf.rclone.ThumbnailPrewarmStore
import com.chiller3.rsaf.ui.AppScreen
import com.chiller3.rsaf.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import kotlin.concurrent.read

class PerformanceActivity : BaseActivity() {
    @Composable override fun ActivityContent() {
        AppTheme { PerformanceScreen(onBack = ::finish) }
    }
}

private data class Dashboard(val stats: JSONObject, val available: Long)

@Composable
private fun PerformanceScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var saved by remember { mutableStateOf(PerformanceController.options) }
    var preset by rememberSaveable { mutableStateOf(saved.profile.name) }
    var inputs by rememberSaveable {
        mutableStateOf(ArrayList(saved.values.map(Int::toString) + saved.prefetchPages.toString()))
    }
    var prefetchEnabled by rememberSaveable { mutableStateOf(saved.prefetchEnabled) }
    var chapterPrefetchEnabled by rememberSaveable { mutableStateOf(saved.chapterPrefetchEnabled) }
    var report by remember { mutableStateOf<Dashboard?>(null) }
    var busy by remember { mutableStateOf(false) }
    var backupFolders by remember { mutableStateOf(ReaderBackupFolders.selected) }
    var pendingRecoveryId by rememberSaveable { mutableStateOf<String?>(null) }
    var recoveryFiles by remember { mutableStateOf<List<RecoveryFile>?>(null) }
    var discard by remember { mutableStateOf<DiscardSnapshot?>(null) }
    var verifiedBackup by remember(discard) { mutableStateOf<String?>(null) }
    var recoveryMessage by remember { mutableStateOf<String?>(null) }
    var message by rememberSaveable { mutableStateOf<String?>(null) }
    val profile = PerformanceProfile.valueOf(preset)
    val prefetchInput = inputs.last()
    val prefetchPages = remember(prefetchInput) { prefetchInput.toBigIntegerOrNull()?.takeIf { it.signum() >= 0 } }
    val draft = remember(preset, inputs, saved.paused, prefetchEnabled, chapterPrefetchEnabled) {
        runCatching {
            PerformanceOptions(profile, inputs.dropLast(1).map(String::toInt), saved.paused,
                prefetchEnabled, requireNotNull(prefetchPages), chapterPrefetchEnabled)
        }.getOrNull()
    }

    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                report = withContext(Dispatchers.IO) {
                    try {
                        val stats = JSONObject(Rcbridge.rbPerformanceStatus())
                        for (key in listOf("cacheBytes", "pendingCount", "pendingBytes", "uploading", "completed")) {
                            stats.getLong(key)
                        }
                        Dashboard(stats, context.filesDir.usableSpace)
                    } catch (_: Exception) { null }
                }
                delay(2_000)
            }
        }
    }
    fun submit(success: Int = R.string.performance_applied, action: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                saved = PerformanceController.options
                backupFolders = ReaderBackupFolders.selected
                message = resources.getString(success)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.localizedMessage ?: resources.getString(R.string.performance_unavailable)
            } finally {
                busy = false
            }
        }
    }

    fun <T> recoveryOperation(action: () -> T, discarding: Boolean = false, success: (T) -> Unit) {
        if (busy) return
        busy = true
        recoveryMessage = null
        scope.launch {
            try {
                success(withContext(Dispatchers.IO) { action() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val messageId = when ((e as? ErrnoException)?.errno) {
                    OsConstants.EBUSY -> R.string.performance_recovery_busy
                    OsConstants.EINPROGRESS -> if (discarding) R.string.performance_discard_finishing
                        else R.string.performance_recovery_unavailable
                    OsConstants.ENOENT, OsConstants.ESTALE, OsConstants.EAGAIN -> R.string.performance_recovery_changed
                    else -> R.string.performance_recovery_unavailable
                }
                recoveryMessage = resources.getString(messageId)
            } finally {
                busy = false
            }
        }
    }

    val saveRecovery = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        val id = pendingRecoveryId
        pendingRecoveryId = null
        if (uri != null && id != null) {
            if (uri.authority == BuildConfig.DOCUMENTS_AUTHORITY) {
                recoveryMessage = resources.getString(R.string.performance_recovery_destination)
                return@rememberLauncherForActivityResult
            }
            recoveryOperation({
                val output = context.contentResolver.openFileDescriptor(uri, "wt")
                    ?: throw IOException(resources.getString(R.string.performance_recovery_unavailable))
                output.use {
                    val error = RbError()
                    try {
                        val fd = ParcelFileDescriptor.dup(it.fileDescriptor).detachFd()
                        if (!Rcbridge.rbRecoveryExport(id, fd.toLong(), error)) {
                            throw error.toException("Recovery copy incomplete")
                        }
                    } catch (e: Exception) {
                        it.closeWithError("Recovery copy incomplete")
                        throw e
                    }
                }
            }) { recoveryMessage = resources.getString(R.string.performance_recovery_saved) }
        }
    }

    val replacementFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) submit(R.string.drive_replacement_verified) {
            require(tree.authority == BuildConfig.DOCUMENTS_AUTHORITY) {
                resources.getString(R.string.drive_replacement_wrong_provider)
            }
            PerformanceController.providerLock.read {
                val error = RbError()
                val doc = RemoteDocuments.toNative(android.provider.DocumentsContract.getTreeDocumentId(tree))
                if (!Rcbridge.rbVerifyConditionalWrites(doc, error)) {
                    throw IOException(resources.getString(R.string.drive_replacement_unverified))
                }
            }
        }
    }

    val readerFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) submit {
            require(tree.authority == BuildConfig.DOCUMENTS_AUTHORITY) {
                resources.getString(R.string.drive_replacement_wrong_provider)
            }
            RemoteDocuments.setReaderBackupFolder(android.provider.DocumentsContract.getTreeDocumentId(tree), true)
        }
    }

    fun listRecoveryFiles() {
        recoveryOperation({ RecoveryFile.list(Rcbridge.rbRecoveryList()) }) { recoveryFiles = it }
    }

    val snapshot = discard
    if (snapshot != null) {
        val chooseBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                verifiedBackup = null
                if (uri.authority == BuildConfig.DOCUMENTS_AUTHORITY) {
                    recoveryMessage = resources.getString(R.string.performance_recovery_destination)
                } else recoveryOperation({
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            digest.update(buffer, 0, n)
                        }
                    } ?: throw IOException("Cannot open backup")
                    digest.digest().joinToString("") { "%02x".format(it) }
                }) { hash ->
                    if (hash == snapshot.sha256) verifiedBackup = hash
                    else recoveryMessage = resources.getString(R.string.performance_backup_mismatch)
                }
            }
        }
        AlertDialog(onDismissRequest = { if (!busy) discard = null },
            title = { Text(stringResource(R.string.performance_discard_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(snapshot.file.location, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(R.string.performance_discard_warning,
                        Formatter.formatShortFileSize(context, snapshot.file.size)))
                    Text(stringResource(R.string.performance_discard_digest, snapshot.sha256))
                    if (snapshot.needsBackup) {
                        Text(stringResource(R.string.performance_backup_required))
                        TextButton(enabled = !busy, onClick = { chooseBackup.launch(arrayOf("*/*")) }) {
                            Text(stringResource(R.string.performance_select_backup))
                        }
                        recoveryMessage?.let { Text(it) }
                    }
                }
            }, confirmButton = {
                TextButton(enabled = !busy && (!snapshot.needsBackup || verifiedBackup != null), onClick = {
                    val backup = verifiedBackup.orEmpty()
                    discard = null
                    recoveryFiles = null
                    recoveryOperation({
                        val error = RbError()
                        if (!Rcbridge.rbRecoveryDiscardWithBackup(snapshot.file.id, snapshot.token, backup, error)) {
                            throw error.toException("Discard interrupted write")
                        }
                    }, discarding = true) { recoveryMessage = resources.getString(R.string.performance_discard_done) }
                }) { Text(stringResource(R.string.performance_discard_confirm), color = MaterialTheme.colorScheme.error) }
            }, dismissButton = {
                TextButton(enabled = !busy, onClick = { discard = null }) { Text(stringResource(android.R.string.cancel)) }
            })
    } else recoveryFiles?.let { files ->
        AlertDialog(onDismissRequest = { if (!busy) recoveryFiles = null },
            title = { Text(stringResource(R.string.performance_recovery)) },
            text = {
                Column {
                    if (files.isEmpty()) Text(stringResource(R.string.performance_recovery_empty))
                    else LazyColumn(Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(files, key = { it.id }) { file ->
                            Column {
                                Text(stringResource(if (file.complete) R.string.performance_recovery_item
                                    else R.string.performance_recovery_partial, file.location,
                                    Formatter.formatShortFileSize(context, file.size)))
                                TextButton(enabled = !busy, onClick = {
                                    pendingRecoveryId = file.id
                                    recoveryFiles = null
                                    saveRecovery.launch(if (file.complete) file.name else file.name + ".partial")
                                }) { Text(stringResource(R.string.performance_recovery_export)) }
                                if (file.discardable) TextButton(enabled = !busy, onClick = {
                                    recoveryOperation({
                                        val error = RbError()
                                        val json = Rcbridge.rbRecoverySnapshot(file.id, error)
                                        if (json.isNullOrEmpty()) throw error.toException("Check interrupted write")
                                        file.discardSnapshot(json)
                                    }) { discard = it }
                                }) { Text(stringResource(R.string.performance_discard_select)) }
                            }
                        }
                    }
                    if (busy) Text(stringResource(R.string.performance_recovery_checking))
                    recoveryMessage?.let { Text(it) }
                }
            }, confirmButton = {
                TextButton(enabled = !busy, onClick = { recoveryFiles = null }) { Text(stringResource(android.R.string.cancel)) }
            })
    }

    AppScreen(title = { Text(stringResource(R.string.performance_title)) }, onBack = onBack) { params ->
        Column(Modifier.verticalScroll(rememberScrollState()).padding(params.contentPadding)
            .padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.performance_active, saved.profile.label),
                style = MaterialTheme.typography.titleMedium)
            val snapshot = report
            if (snapshot == null) {
                Text(stringResource(R.string.performance_unavailable))
            } else {
                val stats = snapshot.stats
                val size = { n: Long -> Formatter.formatShortFileSize(context, n) }
                val limit = saved.value(PerformanceField.CAPACITY) * 1024L * 1024L
                Text(stringResource(R.string.performance_storage, size(stats.getLong("cacheBytes")),
                    size(limit), size(snapshot.available)))
                Text(stringResource(R.string.performance_queue, stats.getInt("pendingCount"),
                    size(stats.getLong("pendingBytes")), stats.getInt("uploading"), stats.getInt("completed")))
                val failures = stats.optJSONArray("failures")
                if (stats.optInt("failed") > 0 || (failures?.length() ?: 0) > 0) {
                    Text(stringResource(R.string.performance_failures, stats.optInt("failed")))
                    if (failures != null) for (index in 0 until minOf(5, failures.length())) {
                        Text(failures.optString(index))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { submit { PerformanceController.action(if (saved.paused) "resume" else "pause") } },
                    enabled = !busy) {
                    Text(stringResource(if (saved.paused) R.string.performance_resume else R.string.performance_pause))
                }
                OutlinedButton(onClick = { submit { PerformanceController.action("retry") } },
                    enabled = !busy && !saved.paused) { Text(stringResource(R.string.performance_retry)) }
            }
            OutlinedButton(onClick = { submit { PerformanceController.action("clearSafe") } }, enabled = !busy) {
                Text(stringResource(R.string.performance_clear))
            }
            OfflineCoverSettings()
            MediaThumbnailSettings()
            OutlinedButton(onClick = ::listRecoveryFiles, enabled = !busy && saved.paused) {
                Text(stringResource(R.string.performance_recovery))
            }
            Text(stringResource(R.string.performance_recovery_hint))
            if (recoveryFiles == null) recoveryMessage?.let { Text(it) }
            OutlinedButton(onClick = { replacementFolder.launch(null) }, enabled = !busy && !saved.paused) {
                Text(stringResource(R.string.drive_replacement_test))
            }
            Text(stringResource(R.string.drive_replacement_hint))
            OutlinedButton(onClick = { readerFolder.launch(null) }, enabled = !busy) {
                Text(stringResource(R.string.reader_backup_add))
            }
            Text(stringResource(R.string.reader_backup_hint))
            for ((id, doc) in backupFolders.entries.sortedBy { it.value }) {
                TextButton(enabled = !busy, onClick = {
                    submit { RemoteDocuments.setReaderBackupFolder(id, false) }
                }) { Text(stringResource(R.string.reader_backup_disable, doc)) }
            }
            Text(stringResource(R.string.performance_profiles), style = MaterialTheme.typography.titleMedium)
            for (choice in PerformanceProfile.entries) {
                FilterChip(selected = choice == profile, enabled = !busy, onClick = {
                    preset = choice.name
                    inputs = ArrayList(choice.defaults().map(Int::toString) + choice.defaultPrefetchPages.toString())
                }, label = { Text(choice.label) })
            }
            FilterChip(selected = chapterPrefetchEnabled, enabled = !busy,
                onClick = { chapterPrefetchEnabled = !chapterPrefetchEnabled },
                label = { Text(stringResource(R.string.performance_mihon_chapter_prefetch)) })
            FilterChip(selected = prefetchEnabled, enabled = !busy,
                onClick = { prefetchEnabled = !prefetchEnabled },
                label = { Text(stringResource(R.string.performance_prefetch_opt_in)) })
            for (field in PerformanceField.entries) {
                val input = inputs[field.ordinal]
                val valid = input.toIntOrNull()?.let { it in field.range } == true
                OutlinedTextField(value = input, onValueChange = { updated ->
                    inputs = ArrayList(inputs).also { it[field.ordinal] = updated }
                }, modifier = Modifier.fillMaxWidth(), label = { Text(field.label) },
                    supportingText = if (valid) null else { { Text("${field.range.first}–${field.range.last}") } },
                    singleLine = true, enabled = !busy, isError = !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            }
            OutlinedTextField(value = prefetchInput, onValueChange = { updated ->
                inputs = ArrayList(inputs).also { it[it.lastIndex] = updated }
            }, modifier = Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.performance_prefetch_pages)) },
                supportingText = if (prefetchPages != null) null else { { Text(stringResource(R.string.performance_prefetch_nonnegative)) } },
                singleLine = true, enabled = !busy, isError = prefetchPages == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            if (draft == null) Text(stringResource(R.string.performance_invalid))
            message?.let { Text(it) }
            Button(onClick = { draft?.let { submit { PerformanceController.apply(it) } } },
                enabled = !busy && draft != null && draft != saved) {
                Text(stringResource(R.string.performance_save))
            }
        }
    }
}

@Composable
private fun OfflineCoverSettings() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val status by CoverSyncJob.status.collectAsState()
    var root by remember { mutableStateOf<String?>(null) }
    var count by remember { mutableStateOf(0) }
    var pending by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var remove by rememberSaveable { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        val state = withContext(Dispatchers.IO) {
            val store = OfflineCovers.selected(context)
            Triple(store?.root, store?.count ?: 0, CoverSyncJob.pending(context))
        }
        root = state.first
        count = state.second
        pending = state.third
        loaded = true
    }
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    reload()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    loaded = false
                    message = resources.getString(R.string.offline_covers_unavailable)
                }
                delay(2_000)
            }
        }
    }
    fun change(action: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                reload()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.localizedMessage ?: resources.getString(R.string.offline_covers_unavailable)
            } finally {
                busy = false
            }
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) change {
            require(tree.authority == BuildConfig.DOCUMENTS_AUTHORITY && DocumentsContract.isTreeUri(tree)) {
                resources.getString(R.string.offline_covers_wrong_folder)
            }
            val id = DocumentsContract.getTreeDocumentId(tree)
            require(DriveCoverSource.supports(id)) {
                resources.getString(R.string.offline_covers_wrong_folder)
            }
            OfflineCovers.get(context).select(id)
            CoverSyncJob.enqueue(context)
        }
    }
    Text(stringResource(R.string.offline_covers_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.offline_covers_hint))
    val selected = root
    if (selected == null) {
        OutlinedButton(enabled = loaded && !busy, onClick = { pick.launch(null) }) {
            Text(stringResource(R.string.offline_covers_select))
        }
    } else {
        val folder = selected.substringAfter(':').substringAfterLast('/').ifEmpty { selected.substringBefore(':') }
        Text(stringResource(R.string.offline_covers_saved, folder, count))
        if (status.running) {
            Text(stringResource(R.string.offline_covers_progress, status.processed, status.total))
        } else if (pending) {
            Text(stringResource(R.string.offline_covers_pending))
        }
        if (status.errors > 0) Text(stringResource(R.string.offline_covers_errors, status.errors))
        OutlinedButton(enabled = !busy && !status.running, onClick = { change { CoverSyncJob.enqueue(context) } }) {
            Text(stringResource(R.string.offline_covers_refresh))
        }
        TextButton(enabled = !busy, onClick = { remove = true }) { Text(stringResource(R.string.offline_covers_remove)) }
    }
    message?.let { Text(it) }
    if (remove && selected != null) {
        AlertDialog(onDismissRequest = { remove = false },
            title = { Text(stringResource(R.string.offline_covers_remove)) },
            text = { Text(stringResource(R.string.offline_covers_remove_hint)) },
            confirmButton = { TextButton(onClick = {
                remove = false
                change {
                    OfflineCovers.get(context).select(null)
                    CoverSyncJob.cancel(context)
                }
            }) { Text(stringResource(R.string.offline_covers_remove)) } },
            dismissButton = { TextButton(onClick = { remove = false }) { Text(stringResource(android.R.string.cancel)) } })
    }
}

private data class MediaThumbnailUiState(
    val stats: ThumbnailCache.Stats = ThumbnailCache.Stats(0, 0L, ThumbnailCache.DEFAULT_MAX_BYTES),
    val configuredMaxMiB: Int = ThumbnailCache.DEFAULT_MAX_MIB,
    val roots: List<Pair<String, String>> = emptyList(),
    val pending: Boolean = false,
    val lastStatus: ThumbnailPrewarmStatus = ThumbnailPrewarmStatus(),
)

@Composable
private fun MediaThumbnailSettings() {
    val context = LocalContext.current
    val resources = LocalResources.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val status by ThumbnailPrewarmJob.status.collectAsState()
    var uiState by remember { mutableStateOf(MediaThumbnailUiState()) }
    var limitInput by rememberSaveable { mutableStateOf(ThumbnailCache.configuredMaxMiB(context).toString()) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var removeTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        val state = withContext(Dispatchers.IO) {
            val maxMiB = ThumbnailCache.configuredMaxMiB(context)
            val stats = ThumbnailCache.existing(context)?.stats()
                ?: ThumbnailCache.Stats(0, 0L, maxMiB.toLong() * 1024L * 1024L)
            val roots = ThumbnailPrewarmStore.selectedRoots(context).map { id ->
                val label = runCatching { RemoteDocuments.toNative(id) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: id.substringAfter(':').ifEmpty { id.substringBefore(':') }
                id to label
            }
            MediaThumbnailUiState(
                stats = stats,
                configuredMaxMiB = maxMiB,
                roots = roots,
                pending = ThumbnailPrewarmJob.pending(context),
                lastStatus = ThumbnailPrewarmStore.readLastStatus(context),
            )
        }
        val previousMaxMiB = uiState.configuredMaxMiB
        uiState = state
        if (!loaded || (limitInput == previousMaxMiB.toString() && state.configuredMaxMiB != previousMaxMiB)) {
            limitInput = state.configuredMaxMiB.toString()
        }
        loaded = true
    }

    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                try {
                    reload()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    loaded = false
                    message = resources.getString(R.string.media_thumbnails_unavailable)
                }
                delay(2_000)
            }
        }
    }

    fun change(successMessage: String? = null, action: () -> Unit) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
                reload()
                if (successMessage != null) {
                    message = successMessage
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.localizedMessage ?: resources.getString(R.string.media_thumbnails_unavailable)
            } finally {
                busy = false
            }
        }
    }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) change {
            require(tree.authority == BuildConfig.DOCUMENTS_AUTHORITY && DocumentsContract.isTreeUri(tree)) {
                resources.getString(R.string.media_thumbnails_wrong_folder)
            }
            val id = DocumentsContract.getTreeDocumentId(tree)
            require(DirectMediaThumbnailSource.supports(id)) {
                resources.getString(R.string.media_thumbnails_wrong_folder)
            }
            if (!ThumbnailPrewarmStore.addRoot(context, id)) {
                throw IllegalArgumentException(resources.getString(R.string.media_thumbnails_folder_exists))
            }
            ThumbnailPrewarmJob.resetStatus()
            ThumbnailPrewarmJob.enqueue(context)
        }
    }

    val parsedLimitMiB = limitInput.toIntOrNull()
        ?.takeIf { it in ThumbnailCache.MIN_MAX_MIB..ThumbnailCache.MAX_MAX_MIB }
    val limitValid = parsedLimitMiB != null

    Text(stringResource(R.string.media_thumbnails_title), style = MaterialTheme.typography.titleMedium)
    Text(stringResource(R.string.media_thumbnails_hint))
    Text(
        stringResource(
            R.string.media_thumbnails_cache_stats,
            uiState.stats.count,
            Formatter.formatShortFileSize(context, uiState.stats.bytes),
            uiState.configuredMaxMiB,
        ),
    )
    OutlinedTextField(
        value = limitInput,
        onValueChange = { limitInput = it },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.media_thumbnails_cache_limit_label)) },
        supportingText = if (limitValid) null else {
            { Text("${ThumbnailCache.MIN_MAX_MIB}–${ThumbnailCache.MAX_MAX_MIB}") }
        },
        singleLine = true,
        enabled = loaded && !busy && !status.running,
        isError = !limitValid,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            enabled = loaded && !busy && !status.running &&
                parsedLimitMiB != null && parsedLimitMiB != uiState.configuredMaxMiB,
            onClick = {
                val targetMiB = parsedLimitMiB ?: return@Button
                change(successMessage = resources.getString(R.string.media_thumbnails_cache_limit_applied)) {
                    ThumbnailCache.setConfiguredMaxMiB(context, targetMiB)
                    val last = ThumbnailPrewarmStore.readLastStatus(context)
                    if (last.cacheFull) {
                        val currentBytes = ThumbnailCache.existing(context)?.stats()?.bytes ?: 0L
                        if (currentBytes < targetMiB.toLong() * 1024L * 1024L) {
                            ThumbnailPrewarmStore.writeLastStatus(context, last.copy(cacheFull = false))
                            ThumbnailPrewarmJob.resetStatus()
                        }
                    }
                }
            },
        ) {
            Text(stringResource(R.string.media_thumbnails_cache_limit_apply))
        }
        OutlinedButton(
            enabled = loaded && !busy && !status.running && (uiState.stats.count > 0 || uiState.stats.bytes > 0L),
            onClick = {
                change {
                    ThumbnailCache.existing(context)?.clear()
                    ThumbnailPrewarmStore.clearProgress(context)
                    ThumbnailPrewarmJob.resetStatus()
                }
            },
        ) {
            Text(stringResource(R.string.media_thumbnails_clear_cache))
        }
    }

    if (uiState.roots.isEmpty()) {
        OutlinedButton(enabled = loaded && !busy, onClick = { pick.launch(null) }) {
            Text(stringResource(R.string.media_thumbnails_select_folder))
        }
    } else {
        val effectiveStatus = if (status.running || status.total > 0 || status.errors > 0 || status.cacheFull) {
            status
        } else {
            uiState.lastStatus
        }
        for ((id, label) in uiState.roots) {
            TextButton(enabled = !busy, onClick = { removeTarget = id }) {
                Text(stringResource(R.string.media_thumbnails_folder_remove, label))
            }
        }
        if (status.running) {
            Text(stringResource(R.string.media_thumbnails_progress, status.processed, status.total))
        } else if (uiState.pending) {
            Text(stringResource(R.string.media_thumbnails_pending))
        }
        if (effectiveStatus.cacheFull) {
            Text(stringResource(R.string.media_thumbnails_cache_full))
        }
        if (effectiveStatus.errors > 0) {
            Text(stringResource(R.string.media_thumbnails_errors, effectiveStatus.errors))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                enabled = loaded && !busy,
                onClick = { pick.launch(null) },
            ) {
                Text(stringResource(R.string.media_thumbnails_add_folder))
            }
            OutlinedButton(
                enabled = !busy && !status.running,
                onClick = { change { ThumbnailPrewarmJob.enqueue(context) } },
            ) {
                Text(stringResource(R.string.media_thumbnails_prewarm_now))
            }
        }
    }
    message?.let { Text(it) }
    val pendingRemove = removeTarget
    val pendingRemoveLabel = uiState.roots.firstOrNull { it.first == pendingRemove }?.second
    if (pendingRemove != null && pendingRemoveLabel != null) {
        AlertDialog(
            onDismissRequest = { removeTarget = null },
            title = { Text(stringResource(R.string.media_thumbnails_remove_folder)) },
            text = { Text(stringResource(R.string.media_thumbnails_remove_hint, pendingRemoveLabel)) },
            confirmButton = {
                TextButton(onClick = {
                    removeTarget = null
                    change {
                        ThumbnailPrewarmJob.removeRoot(context, pendingRemove)
                    }
                }) { Text(stringResource(R.string.media_thumbnails_remove_folder)) }
            },
            dismissButton = {
                TextButton(onClick = { removeTarget = null }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
