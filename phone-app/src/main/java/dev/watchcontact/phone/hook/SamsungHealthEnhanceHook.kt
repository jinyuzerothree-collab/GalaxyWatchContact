package dev.watchcontact.phone.hook

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam
import java.io.File
import java.lang.reflect.Modifier

/**
 * 三星健康与健康服务增强 Hook（内置于 dev.watchcontact.phone，无需依赖外部 WatchSync）：
 * 1. com.sec.android.app.shealth：
 *    - 解锁「3 个月回顾 / 季度动画回顾」入口（animated_report_show_entry_point = true）；
 *    - 解锁 Watch8 追踪器（血管负荷 / 抗氧化指数）与 OCR / 睡眠删除 / 局部导出；
 *    - 放行 AI 餐食扫描仪所需的 SemFloatingFeature AI 版本号（>= 20263）。
 * 2. com.samsung.android.swsportplugin（国行健康服务 3.x：微信运动同步 + AI 餐食扫描仪）：
 *    - 绕过非三星手机的 SemFloatingFeature AI 版本检查，解锁 AI 餐食扫描仪；
 *    - 兜底三星账号状态（SamsungAccountState / SamsungAccountHelper / SamsungAccountInfo），
 *      让微信运动同步与国行健康服务 3.x 在小米手机上正常绑定与同步。
 */
object SamsungHealthEnhanceHook {

    private const val TAG = "GWContact/SHealthEnhance"
    const val PKG_SHEALTH = "com.sec.android.app.shealth"
    const val PKG_HEALTH_SERVICE = "com.samsung.android.swsportplugin"
    private const val AI_VERSION_MIN = 20263
    private const val AI_VERSION_KEY = "SEC_FLOATING_FEATURE_COMMON_CONFIG_AI_VERSION"

    private val BOOL_TRUE_FEATURES = setOf(
        "animated_report_show_entry_point", // 3 个月回顾 / 季度回顾
        "Common_watch8_trackers",
        "sensor_trackers_enable_ocr",
        "phr_import_fhir",
        "sleep_enable_delete_menu",
        "partial_export_data",
        "custom_range_partial_export_data"
    )

    fun handle(lpparam: LoadPackageParam) {
        when (lpparam.packageName) {
            PKG_SHEALTH -> {
                hookSHealthFeatureManager(lpparam.classLoader)
                hookFloatingFeatureAiVersion(lpparam.classLoader)
            }
            PKG_HEALTH_SERVICE -> {
                hookFloatingFeatureAiVersion(lpparam.classLoader)
                hookHealthServiceAccountFallback(lpparam.classLoader)
                hookHealthServiceFoodPhoto(lpparam.classLoader)
            }
        }
    }

    private fun hookSHealthFeatureManager(cl: ClassLoader) {
        val fmCls = XposedHelpers.findClassIfExists(
            "com.samsung.android.app.shealth.config.FeatureManager",
            cl
        ) ?: run {
            XposedBridge.log("$TAG FeatureManager not found in shealth")
            return
        }
        try {
            XposedBridge.hookAllMethods(fmCls, "getBooleanValue", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args?.firstOrNull() as? String ?: return
                    if (key in BOOL_TRUE_FEATURES) {
                        param.result = true
                    } else if (key == "women_health_country_list_for_skin_temperature") {
                        param.result = false
                    }
                }
            })
            XposedBridge.hookAllMethods(fmCls, "getStringValue", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val key = param.args?.firstOrNull() as? String ?: return
                    if (key == "phr_allow_all_countries" || key == "phr_allow_all_countries_csc") {
                        param.result = "US"
                    }
                }
            })
            XposedBridge.log("$TAG Samsung Health FeatureManager hooks armed (3-month recap + Watch8 + OCR)")
        } catch (t: Throwable) {
            XposedBridge.log("$TAG hookSHealthFeatureManager err: $t")
        }
    }

    private fun hookFloatingFeatureAiVersion(cl: ClassLoader) {
        val ffCls = XposedHelpers.findClassIfExists("com.samsung.android.feature.SemFloatingFeature", cl)
            ?: XposedHelpers.findClassIfExists("com.samsung.android.feature.FloatingFeature", cl)
        if (ffCls != null) {
            for (mName in listOf("getInt", "getInteger")) {
                try {
                    XposedBridge.hookAllMethods(ffCls, mName, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val key = param.args?.firstOrNull() as? String ?: return
                            if (key == AI_VERSION_KEY) {
                                param.result = AI_VERSION_MIN
                            }
                        }
                    })
                } catch (_: Throwable) {}
            }
            try {
                XposedBridge.hookAllMethods(ffCls, "getString", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val key = param.args?.firstOrNull() as? String ?: return
                        if (key == AI_VERSION_KEY) {
                            param.result = AI_VERSION_MIN.toString()
                        }
                    }
                })
            } catch (_: Throwable) {}
            XposedBridge.log("$TAG SemFloatingFeature AI version (>= $AI_VERSION_MIN) hook armed")
        }
    }

    private fun hookHealthServiceAccountFallback(cl: ClassLoader) {
        val accountClasses = listOf(
            "com.samsung.android.swsportplugin.account.SamsungAccountState",
            "com.samsung.android.swsportplugin.account.SamsungAccountHelper",
            "com.samsung.android.swsportplugin.account.SamsungAccountInfo"
        )
        var hooked = 0
        for (clsName in accountClasses) {
            val cls = XposedHelpers.findClassIfExists(clsName, cl) ?: continue
            hooked++
            try {
                XposedBridge.hookAllMethods(cls, "isSignedIn", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || param.result != true) {
                            param.throwable = null
                            param.result = true
                        }
                    }
                })
            } catch (_: Throwable) {}
            try {
                XposedBridge.hookAllMethods(cls, "isChildAccount", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        param.result = false
                    }
                })
            } catch (_: Throwable) {}
            for (idMethod in listOf("getAccountId", "getSamsungAccountId")) {
                try {
                    XposedBridge.hookAllMethods(cls, idMethod, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cur = param.result as? String
                            if (param.throwable != null || cur.isNullOrEmpty()) {
                                param.throwable = null
                                param.result = "watchsync_local"
                            }
                        }
                    })
                } catch (_: Throwable) {}
            }
        }
        // 同时兼容直接初始化 AI 静态特征标志的类
        for (candidate in listOf(
            "com.samsung.android.swsportplugin.utils.a",
            "com.samsung.android.swsportplugin.common.FeatureUtils",
            "com.samsung.android.swsportplugin.feature.FeatureManager"
        )) {
            val cls = XposedHelpers.findClassIfExists(candidate, cl) ?: continue
            for (f in cls.declaredFields) {
                if (!Modifier.isStatic(f.modifiers)) continue
                try {
                    f.isAccessible = true
                    if (f.type == Int::class.javaPrimitiveType) {
                        val v = f.getInt(null)
                        if (v in 0 until AI_VERSION_MIN) f.setInt(null, AI_VERSION_MIN)
                    } else if (f.type == Boolean::class.javaPrimitiveType) {
                        f.setBoolean(null, true)
                    }
                } catch (_: Throwable) {}
            }
        }
        XposedBridge.log("$TAG HealthService (swsportplugin) account & AI scanner hooks armed (classes=$hooked)")
    }

    private fun hookHealthServiceFoodPhoto(cl: ClassLoader) {
        val utilCls = XposedHelpers.findClassIfExists("com.samsung.android.swsportplugin.utils.b", cl) ?: return
        try {
            XposedBridge.hookAllMethods(utilCls, "f", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result != null) return
                    val path = param.args?.firstOrNull() as? String ?: return
                    if (!path.startsWith("/storage/")) return
                    try {
                        val f = File(path)
                        if (f.canRead()) {
                            param.result = BitmapFactory.decodeFile(path)
                        }
                    } catch (_: Throwable) {}
                }
            })
        } catch (_: Throwable) {}
    }
}
