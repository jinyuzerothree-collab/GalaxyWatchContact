package dev.watchcontact.watch.service

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import android.util.Log
import dev.watchcontact.protocol.SmsRecord
import dev.watchcontact.watch.hook.HookContracts
import java.util.Collections

/**
 * 手表端短信本地库同步器（支撑“手表原版 Google 短信 ↔ 小米手机小米短信”）：
 * 1. 自动通过 root 为手表本地 Google 短信授权 SMS 权限并设为手表本地默认短信角色；
 * 2. 将小米手机推来的历史短信与实时新短信去重写入手表本地 content://sms/inbox 或 content://sms/sent，
 *    并触发内容变更通知，手表原版 Google 短信无需手机安装 Google 短信即可直接展示完整对话并回复。
 */
object WatchSmsSyncManager {

    private const val TAG = "GWContact/WatchSmsSync"
    private val syncedFingerprints = Collections.synchronizedSet(LinkedHashSet<String>())

    fun isGoogleMessagesInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(HookContracts.GOOGLE_MESSAGES_PKG, 0)
        true
    } catch (_: Throwable) {
        false
    }

    fun launchGoogleMessages(context: Context): Result<Unit> = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(HookContracts.GOOGLE_MESSAGES_PKG)
            ?: throw IllegalStateException("手表未安装 Google 短信")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** 通过 root 一次性为手表原厂三星短信补齐短信权限与本地默认短信角色（不再抢给 Google 短信） */
    fun prepareWatchGoogleMessages(context: Context) {
        val pkg = "com.samsung.android.messaging"
        val cmd = buildString {
            append("pm install-existing --user 0 $pkg >/dev/null 2>&1; ")
            append("pm enable $pkg >/dev/null 2>&1; ")
            append("pm grant $pkg android.permission.READ_SMS >/dev/null 2>&1; ")
            append("pm grant $pkg android.permission.RECEIVE_SMS >/dev/null 2>&1; ")
            append("pm grant $pkg android.permission.SEND_SMS >/dev/null 2>&1; ")
            append("pm grant $pkg android.permission.READ_CONTACTS >/dev/null 2>&1; ")
            append("cmd role add-role-holder --user 0 android.app.role.SMS $pkg >/dev/null 2>&1")
        }
        try {
            Runtime.getRuntime().exec(arrayOf("su", "-c", cmd)).waitFor()
        } catch (_: Throwable) {}
    }

    fun syncBatch(context: Context, records: List<SmsRecord>) {
        if (records.isEmpty()) return
        loadPersistedFingerprints(context)
        var inserted = 0
        for (rec in records) {
            if (insertIntoLocalSmsDb(context, rec, markRead = true)) inserted++
        }
        if (inserted > 0) {
            savePersistedFingerprints(context)
            notifySmsDbChanged(context)
            Log.i(TAG, "Synced $inserted/${records.size} SMS records into watch content://sms")
        }
    }

    fun syncIncoming(context: Context, record: SmsRecord) {
        loadPersistedFingerprints(context)
        val markRead = record.box == SmsRecord.BOX_SENT
        if (insertIntoLocalSmsDb(context, record, markRead = markRead)) {
            savePersistedFingerprints(context)
            notifySmsDbChanged(context)
            Log.i(TAG, "Inserted incoming SMS from ${record.address} (box=${record.box})")
        }
    }

    @Volatile private var loadedPrefs = false

    private fun loadPersistedFingerprints(context: Context) {
        if (loadedPrefs) return
        loadedPrefs = true
        try {
            val set = context.getSharedPreferences("gw_sms_sync", Context.MODE_PRIVATE)
                .getStringSet("fps", emptySet()) ?: emptySet()
            synchronized(syncedFingerprints) { syncedFingerprints.addAll(set) }
        } catch (_: Throwable) {}
    }

    private fun savePersistedFingerprints(context: Context) {
        try {
            val copy = synchronized(syncedFingerprints) { HashSet(syncedFingerprints) }
            context.getSharedPreferences("gw_sms_sync", Context.MODE_PRIVATE)
                .edit().putStringSet("fps", copy).apply()
        } catch (_: Throwable) {}
    }

    private fun insertIntoLocalSmsDb(context: Context, record: SmsRecord, markRead: Boolean): Boolean {
        val normAddr = record.address.filter { it.isDigit() }.takeLast(11).ifBlank { record.address }
        val fp = "${record.box}|$normAddr|${record.date / 10_000L}|${record.body.trim()}"
        synchronized(syncedFingerprints) {
            if (!syncedFingerprints.add(fp)) return false
            if (syncedFingerprints.size > 300) {
                val it = syncedFingerprints.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
        }

        val isSent = record.box == SmsRecord.BOX_SENT
        val uri = if (isSent) "content://sms/sent" else "content://sms/inbox"
        val smsType = if (isSent) 2 else 1
        val readFlag = if (markRead) 1 else 0
        val addrEsc = shellSingleQuote(record.address)
        val bodyEsc = shellSingleQuote(record.body.replace("\n", " "))
        val cmd = "content insert --uri $uri " +
            "--bind address:s:$addrEsc " +
            "--bind body:s:$bodyEsc " +
            "--bind date:l:${record.date} " +
            "--bind type:i:$smsType " +
            "--bind read:i:$readFlag " +
            "--bind seen:i:$readFlag " +
            "--bind status:i:-1 " +
            "--bind sub_id:i:1"
        return try {
            val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
            p.waitFor() == 0
        } catch (t: Throwable) {
            Log.w(TAG, "root content insert SMS failed: $t")
            false
        }
    }

    private fun notifySmsDbChanged(context: Context) {
        try {
            context.contentResolver.notifyChange(Telephony.Sms.CONTENT_URI, null)
            context.contentResolver.notifyChange(Uri.parse("content://mms-sms/conversations"), null)
        } catch (_: Throwable) {}
    }

    private fun shellSingleQuote(s: String): String =
        "'" + s.replace("'", "'\"'\"'") + "'"
}
