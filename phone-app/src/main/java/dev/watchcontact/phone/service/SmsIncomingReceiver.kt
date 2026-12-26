package dev.watchcontact.phone.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony

/**
 * 实时接收小米手机新到短信并推给手表原版 Google 短信（无需安装手机版 Google 短信）。
 */
class SmsIncomingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (msgs.isEmpty()) return
        val sender = msgs.firstOrNull()?.displayOriginatingAddress?.trim().orEmpty()
        val body = buildString { msgs.forEach { append(it.displayMessageBody.orEmpty()) } }
        val ts = msgs.firstOrNull()?.timestampMillis ?: System.currentTimeMillis()
        if (sender.isNotBlank() && body.isNotBlank()) {
            val now = System.currentTimeMillis()
            // 1. 快递取件码短信直推手表实况窗（防 60s 重复）
            val parcelCard = SmsCodeConverter.parseParcelSms(sender, body, ts, "sms")
            if (parcelCard != null) {
                val key = "parcel_${parcelCard.code.orEmpty()}"
                if (parcelCard.code?.isNotBlank() == true && now - (lastParcelSent[key] ?: 0L) >= 60_000L) {
                    lastParcelSent[key] = now
                    PhoneLinkHub.sendCard(parcelCard)
                }
                return
            }
            // 2. 短信验证码直推手表实况窗（绕过 Android 15+/HyperOS 4 敏感通知屏蔽，防 60s 重复）
            SmsCodeConverter.parse(sender, body, ts)?.let { otpCard ->
                val key = "otp_${otpCard.code.orEmpty()}"
                if (otpCard.code?.isNotBlank() == true && now - (lastParcelSent[key] ?: 0L) >= 60_000L) {
                    lastParcelSent[key] = now
                    PhoneLinkHub.sendCard(otpCard)
                }
            }
        }
    }

    companion object {
        private val lastParcelSent = java.util.concurrent.ConcurrentHashMap<String, Long>()
    }
}
