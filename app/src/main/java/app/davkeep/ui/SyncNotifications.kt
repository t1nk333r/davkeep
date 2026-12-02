package app.davkeep.ui

import android.Manifest
import android.accounts.AccountManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import app.davkeep.R
import app.davkeep.core.SyncError
import app.davkeep.sync.AccountSyncReport
import app.davkeep.sync.RunEnd

/**
 * Notifications for the failures that need the user, and only those.
 *
 * Three rules shape this. A notification fires only for a **terminal** class (proxy rejection, a
 * server asking for Credentials, an unavailable certificate, unreadable Credentials, no certificate
 * sent): a transport failure retries itself and a DAV information condition is not a problem. The
 * same failure state notifies **once**: the last signature is kept per Account *and authority*, so
 * a Collection that stays broken does not alert on every interval, while any change in what is
 * wrong alerts again. And one authority's clean run speaks only for itself: contacts syncing again
 * does not dismiss a calendar that is still failing.
 *
 * A cancelled run touches nothing here, because a cancel says nothing about the server.
 */
internal class SyncNotifications(private val context: Context) {

    fun dispatch(report: AccountSyncReport) {
        if (report.end == RunEnd.Cancelled) return
        val label = report.account.name
        val terminalCollections = report.collections.filter { it.error?.errorClass?.terminal == true }
        val runFailure = report.error?.takeIf { it.errorClass.terminal }
        val failure: SyncError? = runFailure ?: terminalCollections.firstOrNull()?.error
        val signature = failure?.let {
            notificationSignature(
                classes = terminalCollections.map { "${it.collectionId}:${it.error?.errorClass}" } +
                    listOfNotNull(runFailure?.let { run -> "run:${run.errorClass}" }),
                summary = it.summary,
            )
        }
        val key = NotifyKey(label, report.authority)
        val canPost = canPost()
        val action = synchronized(LOCK) {
            val state = readState()
            val (next, step) = notificationStep(state, key, signature, canPost)
            if (next != state) writeState(next)
            step
        }
        when (action) {
            NotifyAction.None -> Unit
            NotifyAction.Cancel -> cancel(label)
            is NotifyAction.Post -> post(label, action.text, action.alert)
        }
    }

    /**
     * An authority that no longer has anything selected will not run again, so its failure is
     * forgotten as a clean run of it would forget it: the notification is rewritten from what is
     * left, or cancelled when nothing is.
     */
    fun forget(label: String, authority: String) {
        val action = synchronized(LOCK) {
            val state = readState()
            val key = NotifyKey(label, authority)
            if (key !in state) return
            val (next, step) = notificationStep(state, key, signature = null, canPost = canPost())
            if (next != state) writeState(next)
            step
        }
        when (action) {
            NotifyAction.None -> Unit
            NotifyAction.Cancel -> cancel(label)
            is NotifyAction.Post -> post(label, action.text, action.alert)
        }
    }

    /** Removing an Account also removes the failure it was telling the user about. */
    fun dismiss(label: String) {
        cancel(label)
        synchronized(LOCK) { writeState(readState().filterKeys { it.label != label }) }
    }

    private fun post(label: String, summary: String, alert: Boolean) {
        if (!canPost()) return
        ensureChannel()
        val text = summary.trimEnd() + " " + context.getString(R.string.notification_text_suffix).trim()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_dav)
            .setContentTitle(context.getString(R.string.notification_title_named, label))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(!alert)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(openAccount(label))
            .build()
        // The permission can be revoked between the check above and this call.
        try {
            NotificationManagerCompat.from(context).notify(notificationId(label), notification)
        } catch (e: SecurityException) {
            // Nothing to show it with; the card still says what failed.
        }
    }

    private fun cancel(label: String) {
        NotificationManagerCompat.from(context).cancel(notificationId(label))
    }

    /**
     * The settings screen, opened at this Account's card. The request code is the Account's own, so
     * two Accounts' notifications do not share one PendingIntent and open each other's card.
     */
    private fun openAccount(label: String): PendingIntent = PendingIntent.getActivity(
        context,
        notificationId(label),
        Intent(context, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(AccountManager.KEY_ACCOUNT_NAME, label)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notificationId(label: String): Int = label.hashCode()

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { description = context.getString(R.string.notification_channel_description) },
        )
    }

    /**
     * On API 33+ the app must have been granted POST_NOTIFICATIONS; the user is asked when they
     * start a sync by hand, which is the moment the answer is about something.
     */
    private fun canPost(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    } else {
        NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    private fun readState(): Map<NotifyKey, String> {
        val file = file()
        if (!file.exists()) return emptyMap()
        return decodeNotificationState(file.readLines())
    }

    /** Written beside the file and moved over it, so a killed process leaves one whole state. */
    private fun writeState(state: Map<NotifyKey, String>) {
        val file = file()
        val temporary = File(file.parentFile, file.name + ".tmp")
        temporary.writeText(encodeNotificationState(state))
        val moved = try {
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } catch (e: IOException) {
            false
        } catch (e: UnsupportedOperationException) {
            false
        }
        if (!moved && !temporary.renameTo(file)) {
            file.writeText(temporary.readText())
            temporary.delete()
        }
    }

    private fun file() = File(context.applicationContext.filesDir, FILE_NAME)

    private companion object {
        const val CHANNEL_ID = "sync-failures"
        const val FILE_NAME = "notified-failures.txt"

        /** One lock for the process: contacts and calendar runs finish on different threads. */
        val LOCK = Any()
    }
}

/** Whose failure a remembered signature is: one Account's runs of one authority. */
internal data class NotifyKey(val label: String, val authority: String)

/** What one run does to the shade. */
internal sealed interface NotifyAction {
    data object None : NotifyAction

    data object Cancel : NotifyAction

    /** Show [text]; [alert] is false when this only rewrites a notification already shown. */
    data class Post(val text: String, val alert: Boolean) : NotifyAction
}

/**
 * What a failure is, for "has this already been said": which Collections failed with which class,
 * and the sentence the notification shows, which is what a rebuilt notification needs once another
 * authority's failure is gone.
 */
internal fun notificationSignature(classes: List<String>, summary: String): String =
    classes.sorted().joinToString(",") + SIGNATURE_SEPARATOR + summary.replace('\t', ' ').replace('\n', ' ')

/** The sentence inside a [notificationSignature]. */
internal fun signatureText(signature: String): String = signature.substringAfter(SIGNATURE_SEPARATOR, "")

private const val SIGNATURE_SEPARATOR = "|"

/**
 * The state after one run of [key]'s authority, and what to do about the notification.
 *
 * A failure ([signature] not null) is shown once: the same signature again does nothing, and a
 * failure that cannot be shown is not remembered, so granting the permission later still alerts. A
 * clean run forgets only its own authority. The notification goes only when no authority of the
 * Account is still failing; while one is, it is rewritten quietly from what remains, so it never
 * goes on describing the failure that just cleared.
 */
internal fun notificationStep(
    state: Map<NotifyKey, String>,
    key: NotifyKey,
    signature: String?,
    canPost: Boolean,
): Pair<Map<NotifyKey, String>, NotifyAction> {
    if (signature != null) {
        if (!canPost || state[key] == signature) return state to NotifyAction.None
        return (state + (key to signature)) to NotifyAction.Post(signatureText(signature), alert = true)
    }
    val next = state - key
    val remaining = next.filterKeys { it.label == key.label }
    return when {
        remaining.isEmpty() -> next to NotifyAction.Cancel
        key in state -> next to NotifyAction.Post(signatureText(remaining.values.first()), alert = false)
        else -> next to NotifyAction.None
    }
}

/**
 * Three columns: label, authority and signature. A line from a build that kept one signature per
 * Account has two, and names no authority to forget it by; it is read as nothing and is gone on the
 * next write.
 */
internal fun decodeNotificationState(lines: List<String>): Map<NotifyKey, String> = lines
    .mapNotNull { line ->
        val parts = line.split('\t', limit = 3)
        if (parts.size == 3) NotifyKey(parts[0], parts[1]) to parts[2] else null
    }
    .toMap()

internal fun encodeNotificationState(state: Map<NotifyKey, String>): String =
    state.entries.joinToString("\n") { "${it.key.label}\t${it.key.authority}\t${it.value}" }
