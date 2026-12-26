package dev.watchcontact.watch.hook

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam

/**
 * 手表按应用精细分区分流 Hook（无需刷全机 CSC，各取最优区域满血功能）：
 *
 * 1. 🇨🇳 中国区（CN / CHC / 460 + CMA 中国天气源）：
 *    - com.samsung.android.watch.weather（三星天气 -> 国内直连中国天气网/高德定位，不依赖被墙源）
 *    - com.samsung.android.watch.worldclock / com.samsung.android.watch.findmyphone（本地化兼容）
 * 2. 🇺🇸 美区（US / XAA / 310）：
 *    - com.samsung.android.wear.shealth（三星健康 -> 完整保留美区 Galaxy AI 能量得分 / AGEs / 血管负荷）
 *    - com.samsung.android.bixby.agent / com.google.android.wearable.assistant（完整 AI 语音）
 * 3. 🇰🇷 韩区（KR / KOO / 450）：
 *    - com.samsung.android.shealthmonitor（三星健康监测器 -> 全球唯一同时全开 ECG + 血压 + 睡眠呼吸暂停）
 */
object RegionSplitHook {

    private const val TAG = "GWContact/RegionSplit"

    private data class RegionProfile(
        val label: String,
        val countryIso: String,
        val salesCode: String,
        val countryName: String,
        val mcc: String,
        val operator: String,
        val cscOverrides: Map<String, String> = emptyMap()
    )

    private val PROFILE_CN = RegionProfile(
        label = "CN/CHC",
        countryIso = "CN",
        salesCode = "CHC",
        countryName = "China",
        mcc = "460",
        operator = "46000",
        cscOverrides = mapOf(
            "CscFeature_Weather_ConfigCpType" to "CMA",
            "CscFeature_Common_ConfigOpBrandingForWeather" to "CHN",
            "CscFeature_Common_SupportChina" to "TRUE"
        )
    )

    private val PROFILE_US = RegionProfile(
        label = "US/XAA",
        countryIso = "US",
        salesCode = "XAA",
        countryName = "USA",
        mcc = "310",
        operator = "310260"
    )

    private val PROFILE_KR = RegionProfile(
        label = "KR/KOO",
        countryIso = "KR",
        salesCode = "KOO",
        countryName = "KOREA",
        mcc = "450",
        operator = "45005"
    )

    private val PACKAGE_PROFILES: Map<String, RegionProfile> = mapOf(
        // 中国区：天气、地图定位源
        "com.samsung.android.watch.weather" to PROFILE_CN,
        "com.sec.android.daemonapp" to PROFILE_CN,
        // 美区：三星健康 AI/能量分/AGEs、Bixby、Google/Gemini 助理
        "com.samsung.android.wear.shealth" to PROFILE_US,
        "com.samsung.android.bixby.agent" to PROFILE_US,
        "com.google.android.wearable.assistant" to PROFILE_US,
        "com.google.android.googlequicksearchbox" to PROFILE_US,
        // 韩区：SHM（ECG + 血压 + 呼吸暂停三全）
        "com.samsung.android.shealthmonitor" to PROFILE_KR
    )

    val HANDLED_PACKAGES: Set<String> = PACKAGE_PROFILES.keys

    fun handle(lpparam: LoadPackageParam) {
        val profile = PACKAGE_PROFILES[lpparam.packageName] ?: return
        val enabled = try {
            val prefs = XSharedPreferences(HookContracts.WATCH_APP_PKG, "gw_watch_features")
            prefs.reload()
            prefs.getBoolean("region_split", true)
        } catch (_: Throwable) {
            true
        }
        if (!enabled) {
            XposedBridge.log("$TAG disabled by user toggle for ${lpparam.packageName}")
            return
        }
        val cl = lpparam.classLoader

        val propOverrides = mapOf(
            "ro.csc.countryiso_code" to profile.countryIso,
            "ro.csc.sales_code" to profile.salesCode,
            "ro.csc.country_code" to profile.countryName,
            "persist.omc.sales_code" to profile.salesCode,
            "ro.boot.carrierid" to profile.salesCode
        )

        // 1. Hook SystemProperties & SemSystemProperties
        for (clsName in listOf("android.os.SemSystemProperties", "android.os.SystemProperties")) {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: continue
            try {
                XposedBridge.hookAllMethods(cls, "get", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.firstOrNull() as? String ?: return
                        propOverrides[key]?.let { param.result = it }
                    }
                })
            } catch (_: Throwable) {}
        }

        // 2. Hook Settings.Global (companion_mcc / companion_sim_iso_country)
        try {
            val globalCls = XposedHelpers.findClass("android.provider.Settings\$Global", cl)
            XposedBridge.hookAllMethods(globalCls, "getString", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val key = param.args.getOrNull(1) as? String ?: return
                    when (key) {
                        "companion_mcc" -> param.result = profile.mcc
                        "companion_sim_iso_country" -> param.result = profile.countryIso.lowercase()
                    }
                }
            })
        } catch (_: Throwable) {}

        // 3. Hook TelephonyManager 国家/运营商码
        try {
            val tmCls = XposedHelpers.findClassIfExists("android.telephony.TelephonyManager", cl)
            if (tmCls != null) {
                for (m in listOf("getSimCountryIso", "getNetworkCountryIso")) {
                    XposedBridge.hookAllMethods(tmCls, m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            param.result = profile.countryIso.lowercase()
                        }
                    })
                }
                for (m in listOf("getSimOperator", "getNetworkOperator")) {
                    XposedBridge.hookAllMethods(tmCls, m, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            param.result = profile.operator
                        }
                    })
                }
            }
        } catch (_: Throwable) {}

        // 4. Hook SemCscFeature（重点：三星天气切换中国天气网 CMA 数据源）
        if (profile.cscOverrides.isNotEmpty()) {
            try {
                val cscCls = XposedHelpers.findClassIfExists("com.samsung.android.feature.SemCscFeature", cl)
                if (cscCls != null) {
                    XposedBridge.hookAllMethods(cscCls, "getString", object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val key = param.args.firstOrNull() as? String ?: return
                            profile.cscOverrides[key]?.let { param.result = it }
                        }
                    })
                }
            } catch (_: Throwable) {}
        }

        XposedBridge.log("$TAG armed ${profile.label} for ${lpparam.packageName}")
    }
}
