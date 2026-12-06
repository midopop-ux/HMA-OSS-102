package icu.nullptr.hidemyapplist.xposed

import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ClassLoader
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.lang.reflect.Modifier

object XposedCompat {
    private const val TAG = "HMA-XposedCompat"

    @Volatile
    private var _module: XposedModule? = null

    val module: XposedModule
        get() = _module ?: error("XposedCompat has not been initialized with XposedModule")

    val isInitialized: Boolean
        get() = _module != null

    @Volatile
    var classLoader: ClassLoader? = null

    fun init(mod: XposedModule, cl: ClassLoader? = null) {
        _module = mod
        if (cl != null) {
            classLoader = cl
        }
    }

    private val EMPTY_ARGS: Array<Any?> = emptyArray()

    class HookParam(
        val chain: XposedInterface.Chain,
        val method: Method,
        val thisObject: Any?
    ) {
        private var _args: Array<Any?>? = null
        private var _origArgs: List<Any?>? = null

        val args: Array<Any?>
            get() {
                var current = _args
                if (current == null) {
                    val orig = chain.args
                    _origArgs = orig
                    current = if (orig.isEmpty()) EMPTY_ARGS else orig.toTypedArray()
                    _args = current
                }
                return current
            }

        fun getArg(index: Int): Any? =
            if (_args != null) _args!![index] else chain.getArg(index)

        internal fun getModifiedArgsOrNull(): Array<Any?>? {
            val current = _args ?: return null
            val orig = _origArgs ?: return null
            if (current.isEmpty()) return null
            for (i in orig.indices) {
                if (current[i] !== orig[i]) {
                    return current
                }
            }
            return null
        }

        var isResultSubstituted = false
            private set

        var result: Any? = null
            set(value) {
                field = value
                isResultSubstituted = true
            }

        var throwable: Throwable? = null
    }

    class Unhook(val handle: XposedInterface.HookHandle, val hookedMethod: Method) {
        fun unhook() {
            try {
                handle.unhook()
            } catch (_: Throwable) {}
        }
    }

    fun findClass(className: String, cl: ClassLoader? = null): Class<*> {
        val loader = cl ?: classLoader ?: Thread.currentThread().contextClassLoader ?: ClassLoader.getSystemClassLoader()
        return Class.forName(className, false, loader)
    }

    fun findMethod(clazz: Class<*>, findSuper: Boolean = false, predicate: Method.() -> Boolean): Method {
        var current: Class<*>? = clazz
        while (current != null) {
            for (m in current.declaredMethods) {
                if (predicate(m)) {
                    m.isAccessible = true
                    return m
                }
            }
            if (!findSuper) break
            current = current.superclass
        }
        throw NoSuchMethodException("Method matching predicate not found in ${clazz.name}")
    }

    fun findMethod(className: String, findSuper: Boolean = false, classLoader: ClassLoader? = null, predicate: Method.() -> Boolean): Method {
        val clazz = findClass(className, classLoader)
        return findMethod(clazz, findSuper, predicate)
    }

    fun findMethodOrNull(clazz: Class<*>, findSuper: Boolean = false, predicate: Method.() -> Boolean): Method? {
        return runCatching { findMethod(clazz, findSuper, predicate) }.getOrNull()
    }

    fun findMethodOrNull(className: String, findSuper: Boolean = false, classLoader: ClassLoader? = null, predicate: Method.() -> Boolean): Method? {
        return runCatching { findMethod(className, findSuper, classLoader, predicate) }.getOrNull()
    }

    fun findMethods(clazz: Class<*>, findSuper: Boolean = false, predicate: Method.() -> Boolean): List<Method> {
        val result = mutableListOf<Method>()
        var current: Class<*>? = clazz
        while (current != null) {
            for (m in current.declaredMethods) {
                if (predicate(m)) {
                    m.isAccessible = true
                    result.add(m)
                }
            }
            if (!findSuper) break
            current = current.superclass
        }
        return result
    }

    fun findMethods(className: String, findSuper: Boolean = false, classLoader: ClassLoader? = null, predicate: Method.() -> Boolean): List<Method> {
        val clazz = findClass(className, classLoader)
        return findMethods(clazz, findSuper, predicate)
    }

    fun findConstructor(clazz: Class<*>, predicate: Constructor<*>.() -> Boolean): Constructor<*> {
        for (c in clazz.declaredConstructors) {
            if (predicate(c)) {
                c.isAccessible = true
                return c
            }
        }
        throw NoSuchMethodException("Constructor matching predicate not found in ${clazz.name}")
    }

    fun findConstructor(className: String, classLoader: ClassLoader? = null, predicate: Constructor<*>.() -> Boolean): Constructor<*> {
        val clazz = findClass(className, classLoader)
        return findConstructor(clazz, predicate)
    }

    fun findConstructorOrNull(clazz: Class<*>, predicate: Constructor<*>.() -> Boolean): Constructor<*>? {
        return runCatching { findConstructor(clazz, predicate) }.getOrNull()
    }

    fun findConstructorOrNull(className: String, classLoader: ClassLoader? = null, predicate: Constructor<*>.() -> Boolean): Constructor<*>? {
        return runCatching { findConstructor(className, classLoader, predicate) }.getOrNull()
    }

    fun findField(clazz: Class<*>, findSuper: Boolean = false, predicate: Field.() -> Boolean): Field {
        var current: Class<*>? = clazz
        while (current != null) {
            for (f in current.declaredFields) {
                if (predicate(f)) {
                    f.isAccessible = true
                    return f
                }
            }
            if (!findSuper) break
            current = current.superclass
        }
        throw NoSuchFieldException("Field matching predicate not found in ${clazz.name}")
    }

    fun findField(className: String, findSuper: Boolean = false, classLoader: ClassLoader? = null, predicate: Field.() -> Boolean): Field {
        val clazz = findClass(className, classLoader)
        return findField(clazz, findSuper, predicate)
    }

    fun findFieldOrNull(clazz: Class<*>, findSuper: Boolean = false, predicate: Field.() -> Boolean): Field? {
        return runCatching { findField(clazz, findSuper, predicate) }.getOrNull()
    }

    fun findFieldOrNull(className: String, findSuper: Boolean = false, classLoader: ClassLoader? = null, predicate: Field.() -> Boolean): Field? {
        return runCatching { findField(className, findSuper, classLoader, predicate) }.getOrNull()
    }
}

// Extensions for Member / Constructor
val Constructor<*>.paramCount: Int
    get() = parameterTypes.size

val Member.isStatic: Boolean
    get() = Modifier.isStatic(modifiers)

class CompatBeforeHooker(
    private val targetMethod: Method,
    private val callback: (XposedCompat.HookParam) -> Unit
) : XposedInterface.Hooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val param = XposedCompat.HookParam(chain, targetMethod, chain.thisObject)

        callback(param)

        param.throwable?.let { throw it }

        if (param.isResultSubstituted) {
            return param.result
        }

        val modifiedArgs = param.getModifiedArgsOrNull()
        return if (modifiedArgs != null) {
            chain.proceed(modifiedArgs)
        } else {
            chain.proceed()
        }
    }
}

class CompatAfterHooker(
    private val targetMethod: Method,
    private val callback: (XposedCompat.HookParam) -> Unit
) : XposedInterface.Hooker {
    @Throws(Throwable::class)
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val param = XposedCompat.HookParam(chain, targetMethod, chain.thisObject)

        var caughtThrowable: Throwable? = null
        try {
            param.result = chain.proceed()
        } catch (t: Throwable) {
            caughtThrowable = t
            param.throwable = t
        }

        callback(param)

        if (param.throwable != null && param.throwable !== caughtThrowable) {
            throw param.throwable!!
        }
        if (caughtThrowable != null && param.throwable != null) {
            throw caughtThrowable
        }
        return param.result
    }
}

fun Method.hookBefore(callback: (XposedCompat.HookParam) -> Unit): XposedCompat.Unhook {
    isAccessible = true
    try {
        XposedCompat.module.deoptimize(this)
    } catch (_: Throwable) {}

    val handle = XposedCompat.module.hook(this)
        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
        .intercept(CompatBeforeHooker(this, callback))
    return XposedCompat.Unhook(handle, this)
}

fun Method.hookAfter(callback: (XposedCompat.HookParam) -> Unit): XposedCompat.Unhook {
    isAccessible = true
    try {
        XposedCompat.module.deoptimize(this)
    } catch (_: Throwable) {}

    val handle = XposedCompat.module.hook(this)
        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
        .intercept(CompatAfterHooker(this, callback))
    return XposedCompat.Unhook(handle, this)
}
