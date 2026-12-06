package icu.nullptr.hidemyapplist.xposed.hook

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import icu.nullptr.hidemyapplist.common.Utils.generateRandomHex
import icu.nullptr.hidemyapplist.xposed.HMAService
import icu.nullptr.hidemyapplist.xposed.Logcat.logD
import icu.nullptr.hidemyapplist.xposed.Logcat.logI
import icu.nullptr.hidemyapplist.xposed.XposedCompat
import icu.nullptr.hidemyapplist.xposed.XposedCompat.Unhook
import icu.nullptr.hidemyapplist.xposed.XposedConstants.ACTION_USB_STATE
import icu.nullptr.hidemyapplist.xposed.XposedConstants.ACTIVITY_MANAGER_SERVICE_CLASS
import icu.nullptr.hidemyapplist.xposed.XposedConstants.BROADCAST_CONTROLLER_CLASS
import icu.nullptr.hidemyapplist.xposed.XposedConstants.BROADCAST_PROCESS_QUEUE_CLASS
import icu.nullptr.hidemyapplist.xposed.XposedConstants.BROADCAST_QUEUE_CLASS
import icu.nullptr.hidemyapplist.xposed.XposedConstants.BROADCAST_QUEUE_IMPL_CLASS
import icu.nullptr.hidemyapplist.xposed.XposedConstants.USB_FUNCTION_ADB
import icu.nullptr.hidemyapplist.xposed.hookBefore
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

class BroadcastHook(private val service: HMAService) : IFrameworkHook {
    companion object {
        private const val TAG = "BroadcastHook"
    }

    private class RecordFields(clazz: Class<*>) {
        val callerPackage: Field? = findFieldOrNull(clazz, "callerPackage")
        val targetComp: Field? = findFieldOrNull(clazz, "targetComp")
        val receivers: Field? = findFieldOrNull(clazz, "receivers")
        val intent: Field? = findFieldOrNull(clazz, "intent")

        companion object {
            private fun findFieldOrNull(clazz: Class<*>, name: String): Field? {
                var c: Class<*>? = clazz
                while (c != null) {
                    try {
                        return c.getDeclaredField(name).apply { isAccessible = true }
                    } catch (_: NoSuchFieldException) {
                        c = c.superclass
                    }
                }
                return null
            }
        }
    }

    private val hookList = mutableSetOf<Unhook>()
    private val recordFieldCache = ConcurrentHashMap<Class<*>, RecordFields>()

    override fun load() {
        logI(TAG) { "Load hook" }

        // 1. Hook Modern Broadcast Queue (Android 14+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val processQueueClass = runCatching {
                XposedCompat.findClass(BROADCAST_PROCESS_QUEUE_CLASS)
            }.getOrNull()
            if (processQueueClass != null) {
                for (methodName in listOf("enqueueOutgoingBroadcast", "enqueueOrReplaceBroadcast")) {
                    runCatching {
                        XposedCompat.findMethods(processQueueClass) {
                            name == methodName
                        }.forEach { method ->
                            hookList += method.hookBefore { param ->
                                handleEnqueueBroadcast(param)
                            }
                        }
                    }
                }
            }
        }

        // 2. Hook Legacy Broadcast Queue (Android 14 and below)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val legacyClasses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                listOf(BROADCAST_QUEUE_IMPL_CLASS, BROADCAST_QUEUE_CLASS)
            } else {
                listOf(BROADCAST_QUEUE_CLASS)
            }
            for (className in legacyClasses) {
                val clazz = runCatching { XposedCompat.findClass(className) }.getOrNull() ?: continue
                for (methodName in listOf("enqueueParallelBroadcastLocked", "enqueueOrderedBroadcastLocked")) {
                    runCatching {
                        XposedCompat.findMethods(clazz) {
                            name == methodName
                        }.forEach { method ->
                            hookList += method.hookBefore { param ->
                                handleEnqueueBroadcast(param)
                            }
                        }
                    }
                }
            }
        }

        // 3. Hook broadcastIntentLocked for USB state (BroadcastController on 15+, AMS on 14 and below)
        for (className in listOf(BROADCAST_CONTROLLER_CLASS, ACTIVITY_MANAGER_SERVICE_CLASS)) {
            val clazz = runCatching { XposedCompat.findClass(className) }.getOrNull() ?: continue
            runCatching {
                for (m in clazz.declaredMethods) {
                    if (m.name == "broadcastIntentLocked") {
                        hookList += m.hookBefore { param ->
                            for (arg in param.args) {
                                if (arg is Intent) {
                                    changeUsbStateBroadcast(arg)
                                    break
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleEnqueueBroadcast(param: XposedCompat.HookParam) {
        if (param.args.isEmpty()) return
        // In queue methods, the broadcast record is typically the 1st or 2nd argument
        val record = param.args.firstOrNull { it?.javaClass?.simpleName?.contains("BroadcastRecord") == true }
            ?: (if (param.args.size > 1) param.args[1] else null) ?: return

        val fields = recordFieldCache.getOrPut(record.javaClass) {
            RecordFields(record.javaClass)
        }

        val caller = runCatching { fields.callerPackage?.get(record) as? String }.getOrNull() ?: return
        val component = runCatching { fields.targetComp?.get(record) as? ComponentName }.getOrNull()
        val intentObj = runCatching { fields.intent?.get(record) as? Intent }.getOrNull()
        val targetApp = component?.packageName ?: intentObj?.`package` ?: return

        if (service.shouldHideActivityLaunch(caller, targetApp)) {
            if (param.method.name == "enqueueOrderedBroadcastLocked") {
                // ignore the broadcasts for replacement if they have no receivers
                val receivers = runCatching {
                    fields.receivers?.get(record) as? List<*>
                }.getOrNull()
                if (receivers.isNullOrEmpty()) return
            }

            logD(TAG) { "@${param.method.name}: insecure broadcast query from $caller, target: ${component ?: targetApp}" }

            intentObj?.apply {
                this.component = null
                this.`package` = "com.invalid.${generateRandomHex(8)}"
            }
            service.increaseALFilterCount(caller)
        }
    }

    private fun changeUsbStateBroadcast(intent: Intent) {
        if (service.config.disableActivityLaunchProtection) return
        if (intent.action == ACTION_USB_STATE) {
            intent.removeExtra(USB_FUNCTION_ADB)
        }
    }

    override fun unload() {
        hookList.forEach { it.unhook() }
        hookList.clear()
    }
}
