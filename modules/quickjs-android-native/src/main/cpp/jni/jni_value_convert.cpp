#include "jni_value_convert.h"
#include "jni_handle.h"
#include "jni_object_class.h"
#include <cstring>
#include <cstdlib>
#include <cstdio>
#include <pthread.h>

// KP1.1 跨平台日志: Android 走 __android_log_print, 桌面 JVM 走 fprintf(stderr)
#define TAG "legado_qjs"
#ifdef __ANDROID__

#include <android/log.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#else
#define LOGE(...) fprintf(stderr, "[ERROR][%s] ", TAG); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n")
#endif

// 缓存 Java 类引用,避免每次 FindClass
// Long 类缓存导出给 jni_bridge.cpp 等模块复用
jclass g_LongCls = nullptr;
jmethodID g_LongValueOf = nullptr;

namespace {
    jclass g_BooleanCls = nullptr;
    jclass g_IntegerCls = nullptr;
    jclass g_DoubleCls = nullptr;
    jclass g_ByteCls = nullptr;
    jclass g_ShortCls = nullptr;
    jclass g_FloatCls = nullptr;
    // String 类缓存 (fromJavaObject 热路径: 几乎每个 Java 方法返回值都过 String 判断)
    // 原先每次都 FindClass("java/lang/String") + DeleteLocalRef, 锁 ClassLoader, 显著开销
    jclass g_StringCls = nullptr;
    // NativeObject (com/script/quickjs/NativeObject) - JS Object 在 Kotlin 侧的标记类型
    // 对齐 rhino NativeObject: 业务代码用 is NativeObject 区分 JS 返回的对象与 JsonPath 返回的 Map
    jclass g_NativeObjectCls = nullptr;
    jmethodID g_NativeObjectInitI = nullptr;   // <init>(I)V - 带初始容量
    jmethodID g_NativeObjectPut = nullptr;     // put(Object,Object)Object - 复用 Map.put
    jmethodID g_BooleanValueOf = nullptr;
    jmethodID g_BooleanValue = nullptr;
    // Number 类缓存 (取原语时对任意数值子类取 doubleValue; 含 BigDecimal/Atomic* 等非具体包装类)
    jclass g_NumberCls = nullptr;
    jmethodID g_NumberDoubleValue = nullptr;
    jmethodID g_IntegerValueOf = nullptr;
    jmethodID g_IntegerValue = nullptr;
    jmethodID g_DoubleValueOf = nullptr;
    jmethodID g_DoubleValue = nullptr;
    // 注: g_LongValueOf 提升到文件级全局 (上方), 供 jni_bridge.cpp 复用, 避免重复 FindClass
    jmethodID g_LongValue = nullptr;       // Long.longValue() (fromJavaObject 热路径)
    jmethodID g_ByteValue = nullptr;
    jmethodID g_ShortValue = nullptr;
    jmethodID g_FloatValue = nullptr;
    // 双检锁 + __atomic (替代 std::call_once, 详见 jni_object_class.cpp)。
    bool g_inited = false;
    pthread_mutex_t g_initMutex = PTHREAD_MUTEX_INITIALIZER;

    void doInitClassCache(JNIEnv *env) {
        if (__atomic_load_n(&g_inited, __ATOMIC_ACQUIRE)) return;
        pthread_mutex_lock(&g_initMutex);
        if (g_inited) {
            pthread_mutex_unlock(&g_initMutex);
            return;
        }
        {
            // Boolean
            jclass localBool = env->FindClass("java/lang/Boolean");
            g_BooleanCls = (jclass) env->NewGlobalRef(localBool);
            env->DeleteLocalRef(localBool);
            g_BooleanValueOf = env->GetStaticMethodID(g_BooleanCls, "valueOf",
                                                      "(Z)Ljava/lang/Boolean;");
            g_BooleanValue = env->GetMethodID(g_BooleanCls, "booleanValue", "()Z");
            // Integer
            jclass localInt = env->FindClass("java/lang/Integer");
            g_IntegerCls = (jclass) env->NewGlobalRef(localInt);
            env->DeleteLocalRef(localInt);
            g_IntegerValueOf = env->GetStaticMethodID(g_IntegerCls, "valueOf",
                                                      "(I)Ljava/lang/Integer;");
            g_IntegerValue = env->GetMethodID(g_IntegerCls, "intValue", "()I");
            // Double
            jclass localDouble = env->FindClass("java/lang/Double");
            g_DoubleCls = (jclass) env->NewGlobalRef(localDouble);
            env->DeleteLocalRef(localDouble);
            g_DoubleValueOf = env->GetStaticMethodID(g_DoubleCls, "valueOf",
                                                     "(D)Ljava/lang/Double;");
            g_DoubleValue = env->GetMethodID(g_DoubleCls, "doubleValue", "()D");
            // Number (取原语时任意数值子类都走 doubleValue)
            jclass localNumber = env->FindClass("java/lang/Number");
            g_NumberCls = (jclass) env->NewGlobalRef(localNumber);
            env->DeleteLocalRef(localNumber);
            g_NumberDoubleValue = env->GetMethodID(g_NumberCls, "doubleValue", "()D");
            // Long (用于句柄包装)
            jclass localLong = env->FindClass("java/lang/Long");
            g_LongCls = (jclass) env->NewGlobalRef(localLong);
            env->DeleteLocalRef(localLong);
            g_LongValueOf = env->GetStaticMethodID(g_LongCls, "valueOf", "(J)Ljava/lang/Long;");
            g_LongValue = env->GetMethodID(g_LongCls, "longValue", "()J");
            // Byte (byte[] 元素访问需要, 否则 Byte 会被包装为 JavaObject 导致位运算失败)
            jclass localByte = env->FindClass("java/lang/Byte");
            g_ByteCls = (jclass) env->NewGlobalRef(localByte);
            env->DeleteLocalRef(localByte);
            g_ByteValue = env->GetMethodID(g_ByteCls, "byteValue", "()B");
            // Short
            jclass localShort = env->FindClass("java/lang/Short");
            g_ShortCls = (jclass) env->NewGlobalRef(localShort);
            env->DeleteLocalRef(localShort);
            g_ShortValue = env->GetMethodID(g_ShortCls, "shortValue", "()S");
            // Float
            jclass localFloat = env->FindClass("java/lang/Float");
            g_FloatCls = (jclass) env->NewGlobalRef(localFloat);
            env->DeleteLocalRef(localFloat);
            g_FloatValue = env->GetMethodID(g_FloatCls, "floatValue", "()F");
            // String (fromJavaObject 热路径; toJavaObject 也复用)
            jclass localStr = env->FindClass("java/lang/String");
            g_StringCls = (jclass) env->NewGlobalRef(localStr);
            env->DeleteLocalRef(localStr);
            // NativeObject (com/script/quickjs/NativeObject)
            jclass localNO = env->FindClass("com/script/quickjs/NativeObject");
            g_NativeObjectCls = (jclass) env->NewGlobalRef(localNO);
            env->DeleteLocalRef(localNO);
            g_NativeObjectInitI = env->GetMethodID(g_NativeObjectCls, "<init>", "(I)V");
            g_NativeObjectPut = env->GetMethodID(g_NativeObjectCls, "put",
                                                 "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
        }
        __atomic_store_n(&g_inited, true, __ATOMIC_RELEASE);
        pthread_mutex_unlock(&g_initMutex);
    }

    inline void ensureClassCache(JNIEnv *env) { doInitClassCache(env); }
}

// JNI_OnLoad 提前一次性完成初始化。
void initJniValueConvertCache(JNIEnv *env) { doInitClassCache(env); }

/** JS 值转 Java 对象时的嵌套深度上限 (与 native 端 NativeJsEngine.MAX_JS_DEPTH 同值同口径)。 */
constexpr int kMaxJsDepth = 64;

/**
 * 抛 JsNativeException: 供"转换器自身拒绝"的场景 (如嵌套超深) 用 —— 这类失败没有 JS 侧异常
 * 对象, 只有一条说明。与 JS 异常同路, 调用方按既有契约处理 (env->ExceptionCheck 后立即退出)。
 */
static void throwJsNativeExceptionMessage(JNIEnv *env, const char *message) {
    jclass excCls = env->FindClass("com/script/quickjs/JsNativeException");
    if (!excCls) return;
    jmethodID ctor = env->GetMethodID(excCls, "<init>",
                                      "(Ljava/lang/String;Ljava/lang/String;II)V");
    if (ctor) {
        jstring msgJstr = env->NewStringUTF(message);
        jobject excObj = env->NewObject(excCls, ctor, msgJstr, nullptr, -1, -1);
        if (msgJstr) env->DeleteLocalRef(msgJstr);
        if (excObj) {
            env->Throw((jthrowable) excObj);
            env->DeleteLocalRef(excObj);
        }
    } else {
        env->ThrowNew(excCls, message);
    }
    env->DeleteLocalRef(excCls);
}

jobject JniValueConvert::toJavaObject(JSContext *ctx, JNIEnv *env, JSValue value) {
    return toJavaObject(ctx, env, value, 0);
}

jobject JniValueConvert::toJavaObject(JSContext *ctx, JNIEnv *env, JSValue value, int depth) {
    ensureClassCache(env);

    // 嵌套深度上限: 环状/自引用结构 (`var a={}; a.self=a`) 会让本函数无限递归写穿 C 栈,
    // 整个进程崩溃。如实报错, 不静默截断 —— 静默会变成"规则莫名取不到值"。
    if (depth > kMaxJsDepth) {
        throwJsNativeExceptionMessage(env, "JS 值嵌套超过 64 层 (可能存在循环引用)");
        return nullptr;
    }

    // 异常: 抛出 JsNativeException,返回 null
    if (JS_IsException(value)) {
        // 获取异常对象, 构建含 stack 的完整错误消息 (含行号位置)
        JSValue exc = JS_GetException(ctx);
        throwJsNativeException(ctx, env, exc, "JS Exception");
        JS_FreeValue(ctx, exc);
        return nullptr;
    }

    // null
    if (JS_IsNull(value)) {
        return nullptr;
    }
    // undefined -> null (Java 无 undefined)
    if (JS_IsUndefined(value)) {
        return nullptr;
    }
    // bool
    if (JS_IsBool(value)) {
        int b = JS_ToBool(ctx, value);
        return env->CallStaticObjectMethod(g_BooleanCls, g_BooleanValueOf,
                                           b != 0 ? JNI_TRUE : JNI_FALSE);
    }
    // int32 (quickjs-ng 无 JS_IsInt32, 用 tag 判断)
    if (JS_VALUE_GET_TAG(value) == JS_TAG_INT) {
        int32_t v;
        JS_ToInt32(ctx, &v, value);
        return env->CallStaticObjectMethod(g_IntegerCls, g_IntegerValueOf, v);
    }
    // float64 (JS_TAG_IS_FLOAT64 宏兼容 NAN_BOXING 和非 NAN_BOXING)
    if (JS_TAG_IS_FLOAT64(JS_VALUE_GET_TAG(value))) {
        double v;
        JS_ToFloat64(ctx, &v, value);
        return env->CallStaticObjectMethod(g_DoubleCls, g_DoubleValueOf, v);
    }
    // string
    // 不能用 JS_ToCString (null-terminated C 字符串): JS 字符串含 NUL 字符 (U+0000) 时
    // 会被截断为空串。典型场景: 网易云 weapi 的 "\0".repeat(112) + sk 反转串, 首字节即
    // NUL, JS_ToCString 返回 "" → encryptHex("") → RSA/NoPadding 加密 m=0 → c=0^e mod n=0
    // → encSecKey hex 全 "00"。
    // 修复: 走 UTF-16 路径 (JS_ToCStringLenUTF16 + JNI NewString(jchar*, len)),
    // Java String 内部即 UTF-16, 零损耗且彻底避免 NUL 截断。jchar 在 JNI 中即 uint16_t。
    if (JS_IsString(value)) {
        size_t len16 = 0;
        const uint16_t *u16 = JS_ToCStringLenUTF16(ctx, &len16, value);
        if (!u16) {
            return env->NewStringUTF("");
        }
        jstring jstr = env->NewString((const jchar *) u16, (jsize) len16);
        JS_FreeCStringUTF16(ctx, u16);
        return jstr;
    }
    // JavaObject (自定义类实例) -> 解包返回原始 jobject
    if (JavaObjectClass::isInstance(ctx, value)) {
        jobject obj = JavaObjectClass::getJavaObject(ctx, value);
        // 返回 local ref,调用方负责释放
        return env->NewLocalRef(obj);
    }
    // JS array -> ArrayList (递归转换, 对齐 rhino NativeArray -> List 行为)
    // 必须在 JS_IsObject 之前判断, 否则 array 会被当成 plain object
    if (JS_IsArray(value)) {
        int64_t len64 = 0;
        JS_GetLength(ctx, value, &len64);
        jclass arrayListCls = env->FindClass("java/util/ArrayList");
        jobject list = env->NewObject(arrayListCls,
                                      env->GetMethodID(arrayListCls, "<init>", "(I)V"),
                                      (jint) len64);
        if (!list) {
            env->DeleteLocalRef(arrayListCls);
            return nullptr;
        }
        jmethodID addMethod = env->GetMethodID(arrayListCls, "add", "(Ljava/lang/Object;)Z");
        for (int64_t i = 0; i < len64; i++) {
            JSValue elem = JS_GetPropertyUint32(ctx, value, (uint32_t) i);
            jobject elemObj = toJavaObject(ctx, env, elem, depth + 1);
            JS_FreeValue(ctx, elem);
            // 递归 toJavaObject 抛 JsNativeException 后必须立刻退出, 否则后续
            // CallBooleanMethod / DeleteLocalRef 都属于 "pending exception 下的 JNI 调用",
            // 会污染 JNI 状态 (ART 在 check-jni 下直接 abort)。
            // 注: 原先这里写"表现为远处堆腐败 (JSString header.kind 被覆盖)"是误判 —— 那个
            // 症状来自上游 quickjs-ng 的 JS_ToCStringLenUTF16/JS_FreeCStringUTF16 反推头部,
            // 与 pending exception 无关; 上游已在 PR #1709 修复 (本仓库 pin 已含, 见
            // quickjs-ng/README.md 的「已知本地改动」B 类小节)。
            if (env->ExceptionCheck()) {
                if (elemObj) env->DeleteLocalRef(elemObj);
                env->DeleteLocalRef(arrayListCls);
                env->DeleteLocalRef(list);
                return nullptr;
            }
            // 注意: null 元素也要 add (List 允许 null), 不能跳过
            env->CallBooleanMethod(list, addMethod, elemObj);
            if (elemObj) env->DeleteLocalRef(elemObj);
        }
        env->DeleteLocalRef(arrayListCls);
        return list;
    }
    // JS Promise -> 句柄 (Long)。
    // 必须在 plain object 分支之前: Promise 无自有可枚举属性, 否则会被转成空 NativeObject,
    // 宿主 (QuickJsAsync.settleAndUnwrap) 就无法识别 promise 并泵送后再读 resolved 值。
    if (JS_IsPromise(value)) {
        JSValue dup = JS_DupValue(ctx, value);
        int64_t handle = JsHandleTable::instance().store(ctx, dup);
        return env->CallStaticObjectMethod(g_LongCls, g_LongValueOf, (jlong) handle);
    }
    // JS Error 对象 -> NativeObject (对齐 rhino NativeError, 不转 Throwable)
    //
    // 设计: JS Error 作为返回值/参数时, 转成 NativeObject (含 message/name/stack),
    // 对齐 rhino NativeError (ScriptableObject, 不是 Throwable)。Throwable 只在
    // JS throw 时由 JS_IsException 分支 (上方行 112-123) 产生 (抛 ScriptException)。
    //
    // 为什么不转 ScriptException (Throwable):
    // 1. rhino 从不把 JS Error 对象转 Throwable。eval("new Error()") 返回 NativeError,
    //    只有 throw new Error() 才会包装成 JavaScriptException 抛出。
    // 2. 转 ScriptException 后 return (不 throw), 会让 ScriptException 作为返回值
    //    继续往后走, 导致 AnalyzeRule getElements 的 `it as List<Any>` ClassCastException。
    // 3. catch(e) { AppLog.put(e, e, false) } 在 rhino 下第二参数 Throwable 也会失败
    //    (NativeJavaObject.coerceTypeImpl 报 EvaluatorException), 不需要 QuickJS 越权转换。
    //
    // 为什么手动塞 message/name/stack (不复用下方 plain object 分支枚举):
    // JS Error 的 message/name/stack 是 non-enumerable, 下方 JS_GPN_ENUM_ONLY 拿不到,
    // 会塞进空 NativeObject, 业务拿不到 message。这里手动获取这 3 个标准属性塞入。
    // enumerable 自有属性 (如 e.customField = "abc") 会被忽略, 这是已知取舍 (少见场景)。
    //
    // 必须在 plain object 分支之前, 否则 Error 会被当普通对象塞进空 NativeObject。
    if (JS_IsError(value)) {
        jobject map = env->NewObject(g_NativeObjectCls, g_NativeObjectInitI, (jint) 3);
        if (!map) return nullptr;
        static const char *const kErrKeys[] = {"message", "name", "stack"};
        for (auto kErrKey: kErrKeys) {
            JSValue val = JS_GetPropertyStr(ctx, value, kErrKey);
            jobject valObj = toJavaObject(ctx, env, val, depth + 1);
            JS_FreeValue(ctx, val);
            // 递归 toJavaObject 抛 JsNativeException 时必须立刻退出, 避免 pending
            // exception 下的后续 JNI 调用污染 JNI 状态 (同上方 array 分支的处理)
            if (env->ExceptionCheck()) {
                if (valObj) env->DeleteLocalRef(valObj);
                env->DeleteLocalRef(map);
                return nullptr;
            }
            jstring keyStr = env->NewStringUTF(kErrKey);
            env->CallObjectMethod(map, g_NativeObjectPut, keyStr, valObj);
            env->DeleteLocalRef(keyStr);
            if (valObj) env->DeleteLocalRef(valObj);
        }
        return map;
    }
    // plain JS object (非 function) -> NativeObject (递归转换)
    // 对齐 rhino NativeObject: 业务代码用 is NativeObject 区分 JS 返回的对象与 JsonPath 返回的 Map
    // NativeObject 继承 LinkedHashMap, 仍可当 Map 用 (get/put/entries 等)
    // JS function 仍走句柄包装 (用于 JsFunctionHandle callback)
    if (JS_IsObject(value) && !JS_IsFunction(ctx, value)) {
        JSPropertyEnum *ptab = nullptr;
        uint32_t plen = 0;
        // JS_GPN_STRING_MASK: 只枚举字符串键 (排除 Symbol)
        // JS_GPN_ENUM_ONLY: 只枚举可枚举属性 (排除 non-enumerable)
        int ret = JS_GetOwnPropertyNames(ctx, &ptab, &plen, value,
                                         JS_GPN_STRING_MASK | JS_GPN_ENUM_ONLY);
        if (ret == 0) {
            jobject map = env->NewObject(g_NativeObjectCls, g_NativeObjectInitI, (jint) plen);
            // NewObject 失败时 map 是 NULL 且有 pending JNI 异常, 继续调用任何 JNI
            // 函数都是 UB。先释放 ptab 把 ctx 资源退出, 再让上层看到异常。
            if (!map) {
                for (uint32_t i = 0; i < plen; i++) JS_FreeAtom(ctx, ptab[i].atom);
                js_free(ctx, ptab);
                return nullptr;
            }
            for (uint32_t i = 0; i < plen; i++) {
                const char *key = JS_AtomToCString(ctx, ptab[i].atom);
                JSValue val = JS_GetProperty(ctx, value, ptab[i].atom);
                jobject valObj = toJavaObject(ctx, env, val, depth + 1);
                JS_FreeValue(ctx, val);
                // 递归 toJavaObject 可能抛 JsNativeException (val 是 JS_EXCEPTION 时)。
                // JNI 契约: 有 pending exception 时除 ExceptionClear 等少数函数外都是 UB,
                // 继续 NewStringUTF / CallObjectMethod / DeleteLocalRef 会污染 JNI 状态,
                // 最终堆上其它 JSString header 被随机改写 -> 远处 JS_ToCString -> strv abort。
                if (env->ExceptionCheck()) {
                    JS_FreeCString(ctx, key);
                    JS_FreeAtom(ctx, ptab[i].atom);
                    if (valObj) env->DeleteLocalRef(valObj);
                    // 后续 atom 也要释放, 否则 ctx 持续泄漏 atom
                    for (uint32_t j = i + 1; j < plen; j++) JS_FreeAtom(ctx, ptab[j].atom);
                    js_free(ctx, ptab);
                    env->DeleteLocalRef(map);
                    return nullptr;
                }
                jstring keyStr = env->NewStringUTF(key ? key : "");
                JS_FreeCString(ctx, key);
                env->CallObjectMethod(map, g_NativeObjectPut, keyStr, valObj);
                env->DeleteLocalRef(keyStr);
                if (valObj) env->DeleteLocalRef(valObj);
                JS_FreeAtom(ctx, ptab[i].atom);
            }
            js_free(ctx, ptab);
            return map;
        }
        // GetOwnPropertyNames 失败, 走句柄包装兜底
    }
    // JS function 或其他 object -> 句柄包装 (Java 侧用 JsValue 包装)
    if (JS_IsObject(value)) {
        // DupValue 后存入句柄表,Java 侧拿到 Long 句柄
        JSValue dup = JS_DupValue(ctx, value);
        int64_t handle = JsHandleTable::instance().store(ctx, dup);
        return env->CallStaticObjectMethod(g_LongCls, g_LongValueOf, (jlong) handle);
    }

    // 兜底: 转 string
    const char *str = JS_ToCString(ctx, value);
    jstring jstr = env->NewStringUTF(str ? str : "");
    JS_FreeCString(ctx, str);
    return jstr;
}

JSValue JniValueConvert::fromJavaObject(JSContext *ctx, JNIEnv *env, jobject javaObj) {
    ensureClassCache(env);

    if (javaObj == nullptr) {
        return JS_NULL;
    }

    // GetObjectClass 一次 + IsSameObject 指针比较, boxed 都是 final 所以与 IsInstanceOf 等价,
    // 但省掉 ART 每次的 class 层次比对; wrap 分支 miss 时也不会走 8 遍 hierarchy。
    jclass cls = env->GetObjectClass(javaObj);

    // String (热路径最前, 书源大量返回字符串; UTF-16 路径见旧注释保留在下方 String 分支内)
    if (env->IsSameObject(cls, g_StringCls)) {
        env->DeleteLocalRef(cls);
        // 用 UTF-16 (GetStringChars + JS_NewStringUTF16) 与 toJavaObject 对称。
        // GetStringUTFChars 返回 modified UTF-8, 含 NUL 时 JS_NewString 会截断或
        // 触发 overlong 替换为 U+FFFD; UTF-16 路径零损耗。
        auto jstr = (jstring) javaObj;
        jsize len = env->GetStringLength(jstr);
        if (len == 0) {
            return JS_NewString(ctx, "");
        }
        const jchar *chars = env->GetStringChars(jstr, nullptr);
        if (!chars) {
            return JS_NewString(ctx, "");
        }
        JSValue val = JS_NewStringUTF16(ctx, (const uint16_t *) chars, (size_t) len);
        env->ReleaseStringChars(jstr, chars);
        return val;
    }
    // Integer (循环计数器、size/length 返回)
    if (env->IsSameObject(cls, g_IntegerCls)) {
        env->DeleteLocalRef(cls);
        jint v = env->CallIntMethod(javaObj, g_IntegerValue);
        return JS_NewInt32(ctx, v);
    }
    // Boolean
    if (env->IsSameObject(cls, g_BooleanCls)) {
        env->DeleteLocalRef(cls);
        jboolean b = env->CallBooleanMethod(javaObj, g_BooleanValue);
        return JS_NewBool(ctx, b == JNI_TRUE);
    }
    // Double
    if (env->IsSameObject(cls, g_DoubleCls)) {
        env->DeleteLocalRef(cls);
        jdouble v = env->CallDoubleMethod(javaObj, g_DoubleValue);
        return JS_NewFloat64(ctx, v);
    }
    // Long -> JS Number (float64 避免溢出, binding 返回的 handle 可能超过 int32)
    if (env->IsSameObject(cls, g_LongCls)) {
        env->DeleteLocalRef(cls);
        jlong v = env->CallLongMethod(javaObj, g_LongValue);
        return JS_NewFloat64(ctx, (double) v);
    }
    // Float
    if (env->IsSameObject(cls, g_FloatCls)) {
        env->DeleteLocalRef(cls);
        jfloat v = env->CallFloatMethod(javaObj, g_FloatValue);
        return JS_NewFloat64(ctx, (double) v);
    }
    // Byte (byte[] 元素访问)
    if (env->IsSameObject(cls, g_ByteCls)) {
        env->DeleteLocalRef(cls);
        jbyte v = env->CallByteMethod(javaObj, g_ByteValue);
        return JS_NewInt32(ctx, (int32_t) v);
    }
    // Short
    if (env->IsSameObject(cls, g_ShortCls)) {
        env->DeleteLocalRef(cls);
        jshort v = env->CallShortMethod(javaObj, g_ShortValue);
        return JS_NewInt32(ctx, (int32_t) v);
    }
    env->DeleteLocalRef(cls);

    // 其他 Java 对象 -> JavaObjectClass.wrap (走 exotic trap)
    return JavaObjectClass::wrap(ctx, env, javaObj);
}

bool JniValueConvert::isPrimitiveConvertible(JNIEnv *env, jobject javaObj) {
    if (javaObj == nullptr) return false;
    ensureClassCache(env);
    jclass cls = env->GetObjectClass(javaObj);
    if (cls == nullptr) return false;
    // 限定与 [fromJavaObject] 的原语分支同一批类别: 这些类的 toString() 返回自身,
    // 走包装交回的是对象, JS ToPrimitive 拿不到原语。
    bool primitive = env->IsSameObject(cls, g_StringCls)
            || env->IsSameObject(cls, g_IntegerCls)
            || env->IsSameObject(cls, g_BooleanCls)
            || env->IsSameObject(cls, g_DoubleCls)
            || env->IsSameObject(cls, g_LongCls)
            || env->IsSameObject(cls, g_FloatCls)
            || env->IsSameObject(cls, g_ByteCls)
            || env->IsSameObject(cls, g_ShortCls);
    env->DeleteLocalRef(cls);
    return primitive;
}

bool JniValueConvert::numberValue(JNIEnv *env, jobject javaObj, double *out) {
    if (javaObj == nullptr || out == nullptr) return false;
    ensureClassCache(env);
    if (!env->IsInstanceOf(javaObj, g_NumberCls)) return false;
    jdouble value = env->CallDoubleMethod(javaObj, g_NumberDoubleValue);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    *out = (double) value;
    return true;
}

bool JniValueConvert::booleanValue(JNIEnv *env, jobject javaObj, bool *out) {
    if (javaObj == nullptr || out == nullptr) return false;
    ensureClassCache(env);
    jclass cls = env->GetObjectClass(javaObj);
    if (cls == nullptr) return false;
    bool isBoxed = env->IsSameObject(cls, g_BooleanCls);
    env->DeleteLocalRef(cls);
    if (!isBoxed) return false;
    jboolean value = env->CallBooleanMethod(javaObj, g_BooleanValue);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return false;
    }
    *out = (value == JNI_TRUE);
    return true;
}

int JniValueConvert::getTypeTag(JSContext *ctx, JSValueConst value) {
    if (JS_IsException(value)) return 9;
    if (JS_IsNull(value)) return 0;
    if (JS_IsUndefined(value)) return 1;
    if (JS_IsBool(value)) return 2;
    // quickjs-ng 无 JS_IsInt32/JS_IsFloat64, 用 tag 宏判断
    if (JS_VALUE_GET_TAG(value) == JS_TAG_INT) return 3;
    if (JS_TAG_IS_FLOAT64(JS_VALUE_GET_TAG(value))) return 4;
    if (JS_IsString(value)) return 5;
    if (JavaObjectClass::isInstance(ctx, value)) return 10;
    if (JS_IsObject(value)) {
        // 区分 array/function/object
        if (JS_IsFunction(ctx, value)) return 8;
        if (JS_IsArray(value)) return 7;
        return 6;
    }
    return 6; // 兜底按 object 处理
}

// 判定一行 stack 是否是 wrapJsForEval 产生的壳帧。
//
// wrapJsForEval 把用户 JS 包成 `(function(){return eval(<literal>);})()`,
// 编译后跑出来的 stack 末尾会冒出:
//   "    at <anonymous> (<compile>:1:19)"   ← IIFE 函数体
//   "    at <eval>      (<compile>:1:19)"   ← IIFE 调用本身
// 这两帧对书源作者排错没价值,过滤掉。
//
// 判定:函数名是 <anonymous> 或 <eval> + source 是 <compile> + line 是 1。
// jsLib 帧也走 <compile>,但 jsLib 第一行一般是 lk/merge 这类有名函数(line/col 不在 1:),
// 退一步说,即便 jsLib 第 1 行有匿名 IIFE 报错,把它误判成 wrapper 也只损失一帧,影响有限。
static bool isWrapperFrame(const char *line, size_t len) {
    // "    at <anonymous> (<compile>:1:" / "    at <eval> (<compile>:1:"
    static const char kAnonPrefix[] = "    at <anonymous> (<compile>:1:";
    static const char kEvalPrefix[] = "    at <eval> (<compile>:1:";
    if (len >= sizeof(kAnonPrefix) - 1 &&
        std::memcmp(line, kAnonPrefix, sizeof(kAnonPrefix) - 1) == 0) {
        return true;
    }
    if (len >= sizeof(kEvalPrefix) - 1 &&
        std::memcmp(line, kEvalPrefix, sizeof(kEvalPrefix) - 1) == 0) {
        return true;
    }
    return false;
}

// 从 trimmed stack 首帧中解析 fileName, lineNumber, columnNumber。
//
// QuickJS stack trace 格式: "    at <funcName> (<fileName>:<line>:<col>)"
// 或 "    at <funcName> (<fileName>:<line>)" (无 column 时)。
//
// 变量都存"字符索引", 直观易读。
//
// @param outFileName    输出: fileName (malloc 分配, 调用方 free)
// @param outLineNumber  输出: 行号, 未知时 -1
// @param outColumnNumber 输出: 列号, 未知时 -1
static void parseFirstFrame(
        const char *stack, size_t stackLen,
        char **outFileName, int *outLineNumber, int *outColumnNumber
) {
    *outFileName = nullptr;
    *outLineNumber = -1;
    *outColumnNumber = -1;
    if (!stack || stackLen == 0) return;

    // 首行结尾
    size_t lineEnd = stackLen;
    for (size_t i = 0; i < stackLen; i++) {
        if (stack[i] == '\n') {
            lineEnd = i;
            break;
        }
    }

    // 找 ')' 索引
    size_t idx = lineEnd;
    while (idx > 0 && stack[idx - 1] != ')') idx--;
    if (idx == 0) return;
    size_t rparenIdx = idx - 1;

    // ')' 前找第一个 ':' 索引 (若无 column, 这就是 line 前的 ':')
    idx = rparenIdx;
    while (idx > 0 && stack[idx - 1] != ':') idx--;
    if (idx == 0) return;
    size_t rightColonIdx = idx - 1;

    // rightColon 前再找一个 ':' (若存在则右边是 column, 左边是 line)
    idx = rightColonIdx;
    while (idx > 0 && stack[idx - 1] != ':') idx--;
    bool hasColumn = idx > 0;
    size_t lineColonIdx = hasColumn ? idx - 1 : rightColonIdx;

    // line 前的 ':' 之前找 '('
    idx = lineColonIdx;
    while (idx > 0 && stack[idx - 1] != '(') idx--;
    if (idx == 0) return;
    size_t lparenIdx = idx - 1;

    // fileName: (lparenIdx, lineColonIdx) 开区间
    size_t fnStart = lparenIdx + 1;
    size_t fnEndExcl = lineColonIdx;
    while (fnStart < fnEndExcl && stack[fnStart] == ' ') fnStart++;
    while (fnEndExcl > fnStart && stack[fnEndExcl - 1] == ' ') fnEndExcl--;
    if (fnStart < fnEndExcl) {
        size_t fnLen = fnEndExcl - fnStart;
        *outFileName = (char *) std::malloc(fnLen + 1);
        if (*outFileName) {
            std::memcpy(*outFileName, stack + fnStart, fnLen);
            (*outFileName)[fnLen] = '\0';
        }
    }

    // lineNumber: (lineColonIdx, hasColumn ? rightColonIdx : rparenIdx) 开区间
    char numBuf[32];
    size_t lineEndExcl = hasColumn ? rightColonIdx : rparenIdx;
    if (lineEndExcl > lineColonIdx + 1) {
        size_t numLen = lineEndExcl - lineColonIdx - 1;
        if (numLen < sizeof(numBuf)) {
            std::memcpy(numBuf, stack + lineColonIdx + 1, numLen);
            numBuf[numLen] = '\0';
            *outLineNumber = std::atoi(numBuf);
            if (*outLineNumber <= 0) *outLineNumber = -1;
        }
    }

    // columnNumber: (rightColonIdx, rparenIdx) 开区间, 仅 hasColumn 时提取
    if (hasColumn && rparenIdx > rightColonIdx + 1) {
        size_t colLen = rparenIdx - rightColonIdx - 1;
        if (colLen < sizeof(numBuf)) {
            std::memcpy(numBuf, stack + rightColonIdx + 1, colLen);
            numBuf[colLen] = '\0';
            *outColumnNumber = std::atoi(numBuf);
            if (*outColumnNumber <= 0) *outColumnNumber = -1;
        }
    }
}

// 从 stack 文本末尾起,丢弃连续的 wrapper 壳帧,返回裁剪后的长度。
// stack 形如 "    at foo (...)\n    at bar (...)\n",末尾可能带或不带 \n。
static size_t trimTrailingWrapperFrames(const char *s, size_t n) {
    while (n > 0) {
        // 跳过末尾的 \n
        size_t end = n;
        while (end > 0 && s[end - 1] == '\n') --end;
        if (end == 0) return 0;
        // 找最后一行起点
        size_t start = end;
        while (start > 0 && s[start - 1] != '\n') --start;
        if (!isWrapperFrame(s + start, end - start)) {
            return n;   // 不是壳帧,停在这
        }
        n = start;      // 整段(含前面的 \n)丢弃
    }
    return n;
}

void throwJsNativeException(JSContext *ctx, JNIEnv *env, JSValue exc, const char *fallbackMsg) {
    char *msgStr = JniValueConvert::buildExceptionMessage(ctx, exc);

    // 从 trimmed stack 首帧解析 fileName/lineNumber/columnNumber
    char *parsedFileName = nullptr;
    int parsedLine = -1, parsedCol = -1;
    if (msgStr) {
        size_t msgLen = std::strlen(msgStr);
        const char *stackStart = nullptr;
        for (size_t i = 0; i < msgLen; i++) {
            if (msgStr[i] == '\n') {
                stackStart = msgStr + i + 1;
                break;
            }
        }
        if (stackStart) {
            size_t stackLen = msgLen - (stackStart - msgStr);
            parseFirstFrame(stackStart, stackLen, &parsedFileName, &parsedLine, &parsedCol);
        }
    }

    jclass excCls = env->FindClass("com/script/quickjs/JsNativeException");
    if (excCls) {
        jmethodID ctor = env->GetMethodID(excCls, "<init>",
                                          "(Ljava/lang/String;Ljava/lang/String;II)V");
        if (ctor) {
            jstring msgJstr = env->NewStringUTF(msgStr ? msgStr : fallbackMsg);
            jstring fnJstr = parsedFileName ? env->NewStringUTF(parsedFileName) : nullptr;
            jobject excObj = env->NewObject(excCls, ctor, msgJstr, fnJstr, parsedLine, parsedCol);
            if (msgJstr) env->DeleteLocalRef(msgJstr);
            if (fnJstr) env->DeleteLocalRef(fnJstr);
            if (excObj) {
                env->Throw((jthrowable) excObj);
                env->DeleteLocalRef(excObj);
            }
        } else {
            env->ThrowNew(excCls, msgStr ? msgStr : fallbackMsg);
        }
        env->DeleteLocalRef(excCls);
    }
    std::free(parsedFileName);
    std::free(msgStr);
}

// 非 Error 抛出值 (throw {obj} / throw "str" / throw null 等) 没有自动生成的 stack,
// 无法提供出错位置。对 plain object 枚举可枚举属性生成 "{k: v, ...}" 文本,
// 让用户至少能看出抛的是什么值 (对齐 rhino: 这类 throw 同样无位置信息)。
static const int kMaxThrownProps = 10;

static char *buildObjectPropsText(JSContext *ctx, JSValue obj) {
    JSPropertyEnum *ptab = nullptr;
    uint32_t plen = 0;
    int ret = JS_GetOwnPropertyNames(ctx, &ptab, &plen, obj,
            JS_GPN_STRING_MASK | JS_GPN_ENUM_ONLY);
    if (ret != 0 || plen == 0) {
        if (ptab) js_free(ctx, ptab);
        return nullptr;
    }
    // 预分配: "{" + 每属性约 64B + "}" + NUL, 不够时 realloc 翻倍
    size_t cap = 64 + (size_t) plen * 64;
    char *out = (char *) std::malloc(cap);
    if (!out) {
        for (uint32_t i = 0; i < plen; i++) JS_FreeAtom(ctx, ptab[i].atom);
        js_free(ctx, ptab);
        return nullptr;
    }
    size_t pos = 0;
    out[pos++] = '{';
    uint32_t shown = 0;
    for (uint32_t i = 0; i < plen && shown < kMaxThrownProps; i++) {
        const char *key = JS_AtomToCString(ctx, ptab[i].atom);
        if (!key) continue; // atom 统一在最后释放, 避免此处 continue/下方 break 路径 double-free
        JSValue val = JS_GetProperty(ctx, obj, ptab[i].atom);
        const char *valStr = nullptr;
        if (JS_IsException(val)) {
            // getter/trap 抛异常: 清理异常槽, 值显示为 <unprintable>
            JSValue e2 = JS_GetException(ctx);
            JS_FreeValue(ctx, e2);
        } else {
            valStr = JS_ToCString(ctx, val);
            if (!valStr) {
                // toString 失败 (OOM 等): 清理可能的新异常
                JSValue e2 = JS_GetException(ctx);
                JS_FreeValue(ctx, e2);
            }
        }
        const char *valSafe = valStr ? valStr : "<unprintable>";
        size_t keyLen = std::strlen(key);
        size_t valLen = std::strlen(valSafe);
        size_t need = keyLen + 2 + valLen + 8; // "key: value" + 分隔/收尾 + 尾部余量(ellipsis/}/NUL)
        if (pos + need > cap) {
            size_t newCap = cap * 2;
            char *grown = (char *) std::realloc(out, newCap);
            if (!grown) {
                JS_FreeCString(ctx, key);
                if (valStr) JS_FreeCString(ctx, valStr);
                JS_FreeValue(ctx, val);
                break;
            }
            out = grown;
            cap = newCap;
        }
        if (shown > 0) {
            out[pos++] = ',';
            out[pos++] = ' ';
        }
        std::memcpy(out + pos, key, keyLen);
        pos += keyLen;
        out[pos++] = ':';
        out[pos++] = ' ';
        std::memcpy(out + pos, valSafe, valLen);
        pos += valLen;
        shown++;
        JS_FreeCString(ctx, key);
        if (valStr) JS_FreeCString(ctx, valStr);
        JS_FreeValue(ctx, val);
    }
    if (shown < plen) {
        static const char kEllipsis[] = ", ...";
        std::memcpy(out + pos, kEllipsis, sizeof(kEllipsis) - 1);
        pos += sizeof(kEllipsis) - 1;
    }
    out[pos++] = '}';
    out[pos] = '\0';
    for (uint32_t i = 0; i < plen; i++) JS_FreeAtom(ctx, ptab[i].atom);
    js_free(ctx, ptab);
    return out;
}

// 对 toString 失败 (抛出的值不可字符串化) 的异常值做纯 tag 判定, 生成可读类型描述。
//
// 约束: 此时 ctx 的 current_exception 已被 toString 抛出的新异常占用, 本函数只使用
// tag 宏 / JS_IsXxx / JavaObjectClass::isInstance 等不执行 JS 的判定, 不覆盖该异常,
// 保证 buildExceptionMessage 能继续取出 toString 失败原因。
//
// 返回 malloc 分配的 "JS Exception (thrown value: <类型>)", 调用方 free。
static char *describeThrownValue(JSContext *ctx, JSValue v) {
    const char *kind = nullptr;
    char numBuf[64];
    if (JS_IsNull(v)) {
        kind = "null";
    } else if (JS_IsUndefined(v)) {
        kind = "undefined";
    } else if (JS_IsBool(v)) {
        kind = JS_ToBool(ctx, v) ? "true" : "false";
    } else if (JS_VALUE_GET_TAG(v) == JS_TAG_INT) {
        std::snprintf(numBuf, sizeof(numBuf), "number %d", (int) JS_VALUE_GET_INT(v));
        kind = numBuf;
    } else if (JS_TAG_IS_FLOAT64(JS_VALUE_GET_TAG(v))) {
        std::snprintf(numBuf, sizeof(numBuf), "number %g", JS_VALUE_GET_FLOAT64(v));
        kind = numBuf;
    } else if (JS_IsString(v)) {
        kind = "a string";  // 理论不可达: string 的 JS_ToCString 不会失败
    } else if (JS_IsFunction(ctx, v)) {
        kind = "a function";
    } else if (JS_IsArray(v)) {
        kind = "an array";
    } else if (JavaObjectClass::isInstance(ctx, v)) {
        kind = "a Java object";
    } else {
        kind = "an object";
    }
    static const char kPrefix[] = "JS Exception (thrown value: ";
    size_t kindLen = std::strlen(kind);
    size_t n = sizeof(kPrefix) - 1 + kindLen + 2;  // + ")" + NUL
    char *out = (char *) std::malloc(n);
    if (!out) return nullptr;
    std::memcpy(out, kPrefix, sizeof(kPrefix) - 1);
    std::memcpy(out + sizeof(kPrefix) - 1, kind, kindLen);
    out[n - 2] = ')';
    out[n - 1] = '\0';
    return out;
}

char *JniValueConvert::buildExceptionMessage(JSContext *ctx, JSValue exc) {
    // 1. 获取 message (toString), 如 "TypeError: xxx" / "SyntaxError: ... at line 1 col 6"
    const char *msg = JS_ToCString(ctx, exc);

    // 1.1 toString 失败 (OOM / 自定义 toString 或 getter 抛异常): JS_ToCString 返回
    //     null 且 ctx 的 current_exception 已被 toString 抛出的新异常替换, 取出来转
    //     文本附加到 message, 避免用户只看到裸 "JS Exception" 无法区分是脚本问题
    //     还是引擎桥接问题。
    char *toStringErr = nullptr;
    char *valueDesc = nullptr;
    if (!msg) {
        // 对抛出的原始值做纯 tag 判定生成类型描述。此时不能调用任何可能执行 JS 的
        // API (current_exception 已被 toString 抛出的新异常占用, 再执行 JS 会覆盖它);
        // tag 宏 / JS_IsXxx / JavaObjectClass::isInstance 均不执行 JS, 可安全使用。
        valueDesc = describeThrownValue(ctx, exc);
        JSValue newExc = JS_GetException(ctx);
        if (!JS_IsUndefined(newExc) && !JS_IsNull(newExc)) {
            const char *newMsg = JS_ToCString(ctx, newExc);
            if (newMsg) {
                size_t n = std::strlen(newMsg);
                toStringErr = (char *) std::malloc(n + 1);
                if (toStringErr) std::memcpy(toStringErr, newMsg, n + 1);
                JS_FreeCString(ctx, newMsg);
            }
        }
        JS_FreeValue(ctx, newExc);
    }
    // msgSafe: toString 成功用原文; 失败用类型描述 (仍以 "JS Exception" 开头保持辨识度,
    // 并让用户知道书源抛的是什么类型的值, 而不是面对裸 "JS Exception")。
    const char *msgSafe = msg ? msg : (valueDesc ? valueDesc : "JS Exception");
    size_t msgLen = std::strlen(msgSafe);
    size_t toStringErrLen = toStringErr ? std::strlen(toStringErr) : 0;

    // 2. 若是 Error 对象 (含子类 SyntaxError/TypeError 等), 附加 stack 属性
    //    stack 含调用位置信息, 如 "    at foo (<eval>:3)\n    at <eval>:5"
    //    让用户直接看到出错行号, 而非只有错误类型+消息
    const char *stackStr = nullptr;
    size_t stackKept = 0;
    JSValue stack = JS_UNDEFINED;
    if (JS_IsError(exc)) {
        stack = JS_GetPropertyStr(ctx, exc, "stack");
        if (!JS_IsUndefined(stack) && !JS_IsNull(stack)) {
            stackStr = JS_ToCString(ctx, stack);
            if (stackStr && stackStr[0] != '\0') {
                stackKept = trimTrailingWrapperFrames(stackStr, std::strlen(stackStr));
            }
        }
    }

    // 3. 非 Error 抛出值 (throw "str" / throw {obj} / throw null 等): QuickJS 不会
    //    自动生成 stack, 没有出错位置。附加说明 + 对 plain object 枚举可枚举属性,
    //    让用户能看出抛的是什么值, 而不是面对裸 "JS Exception" 无从下手。
    //    (JavaObject 走 exotic trap, 枚举可能触发反射, 跳过只留说明)
    const bool isError = JS_IsError(exc);
    const char *nonErrorNote = isError ? "" : "(thrown value is not an Error object, no call stack)";
    size_t nonErrorLen = std::strlen(nonErrorNote);
    char *propsStr = nullptr;
    size_t propsLen = 0;
    if (!isError && JS_IsObject(exc) && !JS_IsFunction(ctx, exc) &&
            !JS_IsArray(exc) && !JavaObjectClass::isInstance(ctx, exc)) {
        propsStr = buildObjectPropsText(ctx, exc);
        propsLen = propsStr ? std::strlen(propsStr) : 0;
    }

    // 4. 拼接 message [+ toStringErr] [+ nonErrorNote] [+ props] + '\n' + trimmed stack
    static const char kToStringPrefix[] = "\n  (toString threw: ";
    size_t toStringPrefixLen = sizeof(kToStringPrefix) - 1;
    size_t total = msgLen
            + (toStringErrLen > 0 ? toStringPrefixLen + toStringErrLen + 1 : 0)   // +1 收尾 ')'
            + (nonErrorLen > 0 ? ((msgLen > 0 || toStringErrLen > 0) ? 1 : 0) + nonErrorLen : 0)
            + (propsLen > 0 ? 1 + propsLen : 0)
            + (stackKept > 0 ? 1 + stackKept : 0)
            + 1;
    char *out = (char *) std::malloc(total);
    if (!out) {
        std::free(toStringErr);
        std::free(valueDesc);
        std::free(propsStr);
        if (stackStr) JS_FreeCString(ctx, stackStr);
        if (!JS_IsUndefined(stack)) JS_FreeValue(ctx, stack);
        if (msg) JS_FreeCString(ctx, msg);
        return nullptr;
    }
    size_t pos = 0;
    std::memcpy(out, msgSafe, msgLen);
    pos += msgLen;
    if (toStringErrLen > 0) {
        std::memcpy(out + pos, kToStringPrefix, toStringPrefixLen);
        pos += toStringPrefixLen;
        std::memcpy(out + pos, toStringErr, toStringErrLen);
        pos += toStringErrLen;
        out[pos++] = ')';
    }
    if (nonErrorLen > 0) {
        if (pos > 0 && out[pos - 1] != '\n') out[pos++] = ' ';
        std::memcpy(out + pos, nonErrorNote, nonErrorLen);
        pos += nonErrorLen;
    }
    if (propsLen > 0) {
        out[pos++] = '\n';
        std::memcpy(out + pos, propsStr, propsLen);
        pos += propsLen;
    }
    if (stackKept > 0) {
        out[pos++] = '\n';
        std::memcpy(out + pos, stackStr, stackKept);
        pos += stackKept;
    }
    out[pos] = '\0';

    std::free(toStringErr);
    std::free(valueDesc);
    std::free(propsStr);
    if (stackStr) JS_FreeCString(ctx, stackStr);
    if (!JS_IsUndefined(stack)) JS_FreeValue(ctx, stack);
    if (msg) JS_FreeCString(ctx, msg);
    return out;
}
