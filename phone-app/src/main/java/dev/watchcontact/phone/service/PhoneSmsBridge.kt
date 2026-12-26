package dev.watchcontact.phone.service

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.util.Log
import dev.watchcontact.protocol.SmsRecord
import dev.watchcontact.protocol.SmsSendRequest
import dev.watchcontact.protocol.SmsSendResult
import java.util.Collections

/**
 * 手机端小米短信双向桥（无需在小米手机上安装 Google 短信）：
 * 1. 发信：接收手表原版 Google 短信拦截发来的 FRAME_SMS_SEND，直接调用小米手机真实 SmsManager
 *    发出短信（支持长中文自动拆分多段），系统框架自动同步记录到小米短信会话，并回传发信回执；
 * 2. 同步历史：手表连接后从手机 content://sms（小米短信共用库）读取最近会话推给手表；
 * 3. 实时同步：通过 ContentObserver + SmsIncomingReceiver 监听手机新收/新发短信，实时推表写入手表短信库。
 */
object PhoneSmsBridge {

    private const val TAG = "GWContact/PhoneSms"
    private const val ACTION_SMS_SENT = "dev.watchcontact.phone.ACTION_SMS_SENT"

    private var observer: ContentObserver? = null
    @Volatile private var lastSyncedId: Long = -1L
    private val recentFingerprints = Collections.synchronizedSet(LinkedHashSet<String>())

    fun startObserving(context: Context) {
        if (observer != null) return
        val appCtx = context.applicationContext
        if (appCtx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "READ_SMS not granted yet")
            return
        }
        lastSyncedId = queryLatestSmsId(appCtx)
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                Thread { pushDeltaSinceLast(appCtx) }.start()
            }
        }
        try {
            appCtx.contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, obs)
            observer = obs
            Log.i(TAG, "SMS ContentObserver registered (lastId=$lastSyncedId)")
        } catch (t: Throwable) {
            Log.w(TAG, "registerContentObserver failed: $t")
        }
    }

    fun stopObserving(context: Context) {
        observer?.let {
            try { context.applicationContext.contentResolver.unregisterContentObserver(it) } catch (_: Throwable) {}
        }
        observer = null
    }

    /** 收到手表原版 Google 短信的发信请求 -> 用本机真实 SIM / 小米短信发出 */
    fun sendFromWatch(context: Context, req: SmsSendRequest) {
        val appCtx = context.applicationContext
        if (appCtx.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "SEND_SMS permission missing")
            PhoneLinkHub.sendSmsResult(SmsSendResult(req.reqId, ok = false, error = "手机未授予发送短信权限"))
            return
        }

        try {
            val smsManager: SmsManager = if (Build.VERSION.SDK_INT >= 31) {
                appCtx.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            val action = "$ACTION_SMS_SENT.${req.reqId}"
            val sentReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    try { appCtx.unregisterReceiver(this) } catch (_: Throwable) {}
                    val ok = resultCode == Activity.RESULT_OK
                    val err = if (ok) "" else "SIM发信失败(code=$resultCode)"
                    Log.i(TAG, "SMS sent result req=${req.reqId} ok=$ok code=$resultCode")
                    PhoneLinkHub.sendSmsResult(SmsSendResult(req.reqId, ok = ok, error = err))
                    if (ok) {
                        // 标记指纹，避免 ContentObserver 重复回推刚发出的短信
                        rememberFingerprint(req.address, req.body, SmsRecord.BOX_SENT)
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(sentReceiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(sentReceiver, IntentFilter(action))
            }

            val sentPi = PendingIntent.getBroadcast(
                appCtx,
                req.reqId.hashCode(),
                Intent(action).setPackage(appCtx.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            )

            val parts = smsManager.divideMessage(req.body)
            if (parts.size <= 1) {
                smsManager.sendTextMessage(req.address, null, req.body, sentPi, null)
            } else {
                val sentIntents = ArrayList<PendingIntent>(parts.size).apply {
                    add(sentPi)
                    for (i in 1 until parts.size) {
                        add(
                            PendingIntent.getBroadcast(
                                appCtx,
                                (req.reqId + "_$i").hashCode(),
                                Intent("$action.$i").setPackage(appCtx.packageName),
                                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
                            )
                        )
                    }
                }
                smsManager.sendMultipartTextMessage(req.address, null, parts, sentIntents, null)
            }
            Log.i(TAG, "Dispatched watch SMS to ${req.address} (${parts.size} part(s))")
        } catch (t: Throwable) {
            Log.e(TAG, "sendFromWatch failed: $t")
            PhoneLinkHub.sendSmsResult(SmsSendResult(req.reqId, ok = false, error = t.message ?: "发信异常"))
        }
    }

    /** 连接手表后批量同步小米短信库里最近 N 条收发记录到手表 */
    fun syncRecentSms(context: Context, limit: Int = 30): Int {
        val appCtx = context.applicationContext
        if (appCtx.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return 0
        }
        val list = mutableListOf<SmsRecord>()
        var maxId = lastSyncedId
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )
        try {
            appCtx.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.TYPE} IN (1, 2)",
                null,
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                while (c.moveToNext() && list.size < limit) {
                    val id = c.getLong(0)
                    val addr = c.getString(1)?.trim().orEmpty()
                    val body = c.getString(2).orEmpty()
                    val date = c.getLong(3)
                    val type = c.getInt(4)
                    if (addr.isBlank() || body.isBlank()) continue
                    if (id > maxId) maxId = id
                    val box = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) SmsRecord.BOX_SENT else SmsRecord.BOX_INBOX
                    rememberFingerprint(addr, body, box)
                    list.add(
                        SmsRecord(
                            id = "mi_$id",
                            address = addr,
                            contactName = lookupContactName(appCtx, addr),
                            body = body,
                            date = date,
                            box = box
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "syncRecentSms failed: $t")
        }
        if (maxId > lastSyncedId) lastSyncedId = maxId
        if (list.isNotEmpty()) {
            // 按时间正序下发，确保手表会话顺序自然
            PhoneLinkHub.sendSmsSync(list.reversed())
        }
        return list.size
    }

    fun onIncomingBroadcast(context: Context, address: String, body: String, timestamp: Long) {
        if (address.isBlank() || body.isBlank()) return
        if (!rememberFingerprint(address, body, SmsRecord.BOX_INBOX)) return
        val record = SmsRecord(
            id = "rx_${timestamp}_${body.hashCode()}",
            address = address,
            contactName = lookupContactName(context, address),
            body = body,
            date = timestamp,
            box = SmsRecord.BOX_INBOX
        )
        PhoneLinkHub.sendSmsIncoming(record)
    }

    private fun pushDeltaSinceLast(context: Context) {
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )
        try {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms._ID} > ? AND ${Telephony.Sms.TYPE} IN (1, 2)",
                arrayOf(lastSyncedId.coerceAtLeast(0L).toString()),
                "${Telephony.Sms._ID} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val addr = c.getString(1)?.trim().orEmpty()
                    val body = c.getString(2).orEmpty()
                    val date = c.getLong(3)
                    val type = c.getInt(4)
                    if (id > lastSyncedId) lastSyncedId = id
                    if (addr.isBlank() || body.isBlank()) continue
                    val box = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) SmsRecord.BOX_SENT else SmsRecord.BOX_INBOX
                    if (!rememberFingerprint(addr, body, box)) continue
                    PhoneLinkHub.sendSmsIncoming(
                        SmsRecord(
                            id = "mi_$id",
                            address = addr,
                            contactName = lookupContactName(context, addr),
                            body = body,
                            date = date,
                            box = box
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "pushDeltaSinceLast failed: $t")
        }
    }

    private fun queryLatestSmsId(context: Context): Long = try {
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            "${Telephony.Sms._ID} DESC"
        )?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
    } catch (_: Throwable) {
        0L
    }

    private fun lookupContactName(context: Context, phone: String): String {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phone))
            context.contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0).orEmpty() else "" }
                .orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun rememberFingerprint(address: String, body: String, box: Int): Boolean {
        val norm = address.filter { it.isDigit() }.takeLast(11)
        val fp = "$box|$norm|${body.trim()}"
        synchronized(recentFingerprints) {
            if (!recentFingerprints.add(fp)) return false
            if (recentFingerprints.size > 120) {
                val it = recentFingerprints.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                }
            }
            return true
        }
    }
}
