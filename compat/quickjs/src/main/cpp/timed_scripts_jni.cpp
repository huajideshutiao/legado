// SPDX-License-Identifier: GPL-3.0-only
#include <jni.h>
#include <chrono>
#include <cstdint>
#include <limits>
#include <memory>
#include <string>

extern "C" {
#include "quickjs/quickjs.h"
}

namespace {

using Clock = std::chrono::steady_clock;
constexpr uint64_t kMaxSafeTimeoutMs = 9007199254740991ULL;

struct InterruptState {
    JNIEnv* env;
    jobject thread;
    jmethodID isInterrupted;
    jclass helperClass;
    jmethodID md5Method;
    jmethodID exceptionFactory;
    jclass stringClass;
    jmethodID stringConstructor;
    jobject utf8Charset;
    Clock::time_point started;
    uint64_t timeoutMs = kMaxSafeTimeoutMs;
    bool timedOut = false;
    bool cancelled = false;
};

class ScopedValue {
public:
    ScopedValue(JSContext* context, JSValue value) : context_(context), value_(value) {}
    ~ScopedValue() { JS_FreeValue(context_, value_); }
    ScopedValue(const ScopedValue&) = delete;
    ScopedValue& operator=(const ScopedValue&) = delete;

    JSValueConst get() const { return value_; }
    JSValue release() {
        JSValue value = value_;
        value_ = JS_UNDEFINED;
        return value;
    }

private:
    JSContext* context_;
    JSValue value_;
};

bool checkStop(InterruptState* state) {
    if (state->env->CallBooleanMethod(state->thread, state->isInterrupted)) {
        state->cancelled = true;
        return true;
    }
    if (state->env->ExceptionCheck()) return true;

    const auto elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
        Clock::now() - state->started).count();
    if (elapsed >= 0 && static_cast<uint64_t>(elapsed) >= state->timeoutMs) {
        state->timedOut = true;
        return true;
    }
    return false;
}

int interruptHandler(JSRuntime*, void* opaque) {
    return checkStop(static_cast<InterruptState*>(opaque)) ? 1 : 0;
}

void throwJavaException(JNIEnv* env, const char* className, const char* message) {
    jclass exceptionClass = env->FindClass(className);
    if (exceptionClass != nullptr) env->ThrowNew(exceptionClass, message);
}

jstring newJavaUtf8String(JNIEnv* env, const InterruptState& state, const char* utf8, size_t length) {
    if (length > static_cast<size_t>(std::numeric_limits<jsize>::max())) {
        throwJavaException(env, "java/lang/OutOfMemoryError", "QuickJS string exceeds Java array size");
        return nullptr;
    }
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(length));
    if (bytes == nullptr) return nullptr;
    if (length != 0) {
        env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(length),
                                reinterpret_cast<const jbyte*>(utf8));
    }
    if (env->ExceptionCheck()) {
        env->DeleteLocalRef(bytes);
        return nullptr;
    }
    auto result = static_cast<jstring>(env->NewObject(
        state.stringClass, state.stringConstructor, bytes, state.utf8Charset));
    env->DeleteLocalRef(bytes);
    return result;
}

std::string readUtf8Bytes(JNIEnv* env, jbyteArray bytes) {
    const jsize length = env->GetArrayLength(bytes);
    std::string result(static_cast<size_t>(length), '\0');
    if (length != 0) {
        env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(&result[0]));
    }
    return result;
}

JSValue md5Call(JSContext* context, JSValueConst, int argc, JSValueConst* argv) {
    auto* state = static_cast<InterruptState*>(JS_GetContextOpaque(context));
    if (argc != 1 || !JS_IsString(argv[0])) {
        return JS_ThrowTypeError(context, "md5X expects one string argument");
    }

    size_t inputLength = 0;
    const char* inputUtf8 = JS_ToCStringLen(context, &inputLength, argv[0]);
    if (inputUtf8 == nullptr) return JS_EXCEPTION;
    jstring input = newJavaUtf8String(state->env, *state, inputUtf8, inputLength);
    JS_FreeCString(context, inputUtf8);
    if (input == nullptr || state->env->ExceptionCheck()) return JS_EXCEPTION;

    auto output = static_cast<jstring>(state->env->CallStaticObjectMethod(
        state->helperClass, state->md5Method, input));
    state->env->DeleteLocalRef(input);
    if (state->env->ExceptionCheck()) {
        if (output != nullptr) state->env->DeleteLocalRef(output);
        return JS_EXCEPTION;
    }
    if (output == nullptr) return JS_ThrowTypeError(context, "md5X returned null");

    const jsize outputLength = state->env->GetStringLength(output);
    const jchar* outputChars = state->env->GetStringChars(output, nullptr);
    if (outputChars == nullptr) {
        state->env->DeleteLocalRef(output);
        return JS_EXCEPTION;
    }
    std::string outputUtf8;
    outputUtf8.reserve(static_cast<size_t>(outputLength));
    for (jsize i = 0; i < outputLength; ++i) {
        if (outputChars[i] > 0x7f) {
            state->env->ReleaseStringChars(output, outputChars);
            state->env->DeleteLocalRef(output);
            return JS_ThrowTypeError(context, "md5X must return ASCII text");
        }
        outputUtf8.push_back(static_cast<char>(outputChars[i]));
    }
    state->env->ReleaseStringChars(output, outputChars);
    state->env->DeleteLocalRef(output);
    return JS_NewStringLen(context, outputUtf8.data(), outputUtf8.size());
}

jstring valueToJavaString(JNIEnv* env, JSContext* context, const InterruptState& state,
                          JSValueConst value) {
    size_t length = 0;
    const char* utf8 = JS_ToCStringLen(context, &length, value);
    if (utf8 == nullptr) return nullptr;
    jstring result = newJavaUtf8String(env, state, utf8, length);
    JS_FreeCString(context, utf8);
    return result;
}

void throwQuickJsExceptionObject(JNIEnv* env, const InterruptState& state,
                                 jstring detail, jstring jsStack) {
    jobject exceptionObject = env->CallStaticObjectMethod(
        state.helperClass, state.exceptionFactory, detail, jsStack);
    if (!env->ExceptionCheck() && exceptionObject != nullptr) {
        env->Throw(static_cast<jthrowable>(exceptionObject));
    }
}

void throwQuickJsTimeout(JNIEnv* env, const InterruptState& state) {
    const std::string message = "Script evaluation timed out after " +
        std::to_string(state.timeoutMs) + " ms";
    jstring detail = newJavaUtf8String(env, state, message.data(), message.size());
    if (detail != nullptr && !env->ExceptionCheck()) {
        throwQuickJsExceptionObject(env, state, detail, nullptr);
        env->DeleteLocalRef(detail);
    }
}

void throwStopException(JNIEnv* env, const InterruptState& state) {
    if (state.cancelled) {
        throwJavaException(env, "java/util/concurrent/CancellationException", "Script evaluation cancelled");
    } else if (state.timedOut) {
        throwQuickJsTimeout(env, state);
    }
}

void throwQuickJsException(JNIEnv* env, JSContext* context, const InterruptState& state) {
    ScopedValue exception(context, JS_GetException(context));
    if (state.cancelled) {
        throwJavaException(env, "java/util/concurrent/CancellationException", "Script evaluation cancelled");
        return;
    }
    ScopedValue message(context, JS_GetPropertyStr(context, exception.get(), "message"));
    ScopedValue stack(context, JS_GetPropertyStr(context, exception.get(), "stack"));

    if (state.timedOut) {
        const std::string timeoutMessage = "Script evaluation timed out after " +
            std::to_string(state.timeoutMs) + " ms";
        jstring detail = newJavaUtf8String(
            env, state, timeoutMessage.data(), timeoutMessage.size());
        jstring jsStack = JS_IsUndefined(stack.get())
            ? nullptr
            : valueToJavaString(env, context, state, stack.get());
        if (!env->ExceptionCheck()) throwQuickJsExceptionObject(env, state, detail, jsStack);
        if (detail != nullptr) env->DeleteLocalRef(detail);
        if (jsStack != nullptr) env->DeleteLocalRef(jsStack);
        return;
    }
    jstring detail = valueToJavaString(env, context, state,
        JS_IsUndefined(message.get()) ? exception.get() : message.get());
    jstring jsStack = JS_IsUndefined(stack.get())
        ? nullptr
        : valueToJavaString(env, context, state, stack.get());
    if (!env->ExceptionCheck()) throwQuickJsExceptionObject(env, state, detail, jsStack);
    if (detail != nullptr) env->DeleteLocalRef(detail);
    if (jsStack != nullptr) env->DeleteLocalRef(jsStack);
}

bool initializeJni(InterruptState& state) {
    JNIEnv* env = state.env;
    jclass threadClass = env->GetObjectClass(state.thread);
    if (threadClass == nullptr) return false;
    state.isInterrupted = env->GetMethodID(threadClass, "isInterrupted", "()Z");
    env->DeleteLocalRef(threadClass);
    if (state.isInterrupted == nullptr) return false;

    state.md5Method = env->GetStaticMethodID(state.helperClass, "md5", "(Ljava/lang/String;)Ljava/lang/String;");
    state.exceptionFactory = env->GetStaticMethodID(
        state.helperClass, "scriptException",
        "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/RuntimeException;");
    state.stringClass = env->FindClass("java/lang/String");
    if (state.stringClass == nullptr) return false;
    state.stringConstructor = env->GetMethodID(
        state.stringClass, "<init>", "([BLjava/nio/charset/Charset;)V");
    jclass standardCharsets = env->FindClass("java/nio/charset/StandardCharsets");
    if (standardCharsets == nullptr) return false;
    jfieldID utf8Field = env->GetStaticFieldID(
        standardCharsets, "UTF_8", "Ljava/nio/charset/Charset;");
    if (utf8Field == nullptr) return false;
    state.utf8Charset = env->GetStaticObjectField(standardCharsets, utf8Field);
    env->DeleteLocalRef(standardCharsets);
    return state.md5Method != nullptr && state.exceptionFactory != nullptr &&
        state.stringConstructor != nullptr && state.utf8Charset != nullptr && !env->ExceptionCheck();
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_io_legado_compat_quickjs_TimedScripts_nativeEvaluate(
    JNIEnv* env, jclass type, jbyteArray sourceBytes, jbyteArray optionsBytes, jobject thread) {
    if (sourceBytes == nullptr || optionsBytes == nullptr || thread == nullptr) {
        throwJavaException(env, "java/lang/NullPointerException", "QuickJS evaluation input is null");
        return nullptr;
    }

    const std::string source = readUtf8Bytes(env, sourceBytes);
    const std::string options = readUtf8Bytes(env, optionsBytes);
    if (env->ExceptionCheck()) return nullptr;

    InterruptState state{};
    state.env = env;
    state.thread = thread;
    state.helperClass = type;
    state.started = Clock::now();
    if (!initializeJni(state)) return nullptr;

    std::unique_ptr<JSRuntime, decltype(&JS_FreeRuntime)> runtime(JS_NewRuntime(), JS_FreeRuntime);
    if (!runtime) {
        throwJavaException(env, "java/lang/OutOfMemoryError", "Cannot create QuickJS runtime");
        return nullptr;
    }
    JS_SetInterruptHandler(runtime.get(), interruptHandler, &state);
    std::unique_ptr<JSContext, decltype(&JS_FreeContext)> context(
        JS_NewContext(runtime.get()), JS_FreeContext);
    if (!context) {
        throwJavaException(env, "java/lang/OutOfMemoryError", "Cannot create QuickJS context");
        return nullptr;
    }
    JS_SetContextOpaque(context.get(), &state);

    static const char optionsFunctionSource[] = R"JS(
        ((text) => {
            const options = JSON.parse(text);
            if (options === null || typeof options !== 'object' || Array.isArray(options))
                throw new TypeError('Invalid script options');
            const has = Object.prototype.hasOwnProperty;
            const timeout = has.call(options, 'timeout') ? options.timeout : 5000;
            if (typeof timeout !== 'number' || !Number.isSafeInteger(timeout) ||
                timeout < 1 || timeout > 9007199254740991)
                throw new TypeError('Invalid script timeout');
            const globals = has.call(options, 'globals') ? options.globals : {};
            if (globals === null || typeof globals !== 'object' || Array.isArray(globals) ||
                has.call(globals, 'md5X'))
                throw new TypeError('Invalid script globals');
            return { timeout, globals };
        })
    )JS";
    ScopedValue optionsFunction(context.get(), JS_Eval(
        context.get(), optionsFunctionSource, sizeof(optionsFunctionSource) - 1,
        "spider-options.js", JS_EVAL_TYPE_GLOBAL));
    if (JS_IsException(optionsFunction.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    ScopedValue optionsString(context.get(), JS_NewStringLen(
        context.get(), options.data(), options.size()));
    if (JS_IsException(optionsString.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    JSValue optionsArguments[] = {optionsString.get()};
    ScopedValue parsedOptions(context.get(), JS_Call(
        context.get(), optionsFunction.get(), JS_UNDEFINED, 1, optionsArguments));
    if (JS_IsException(parsedOptions.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    ScopedValue timeoutValue(context.get(), JS_GetPropertyStr(
        context.get(), parsedOptions.get(), "timeout"));
    ScopedValue globals(context.get(), JS_GetPropertyStr(
        context.get(), parsedOptions.get(), "globals"));
    int64_t timeoutMs = 0;
    if (JS_ToInt64(context.get(), &timeoutMs, timeoutValue.get()) < 0) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    state.timeoutMs = static_cast<uint64_t>(timeoutMs);

    ScopedValue globalObject(context.get(), JS_GetGlobalObject(context.get()));
    ScopedValue md5Function(context.get(), JS_NewCFunction(
        context.get(), md5Call, "md5X", 1));
    if (JS_IsException(globalObject.get()) || JS_IsException(md5Function.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    const int setResult = JS_SetPropertyStr(
        context.get(), globalObject.get(), "md5X", md5Function.release());
    if (setResult < 0) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    if (setResult == 0) {
        throwJavaException(env, "java/lang/IllegalStateException", "Cannot bind md5X");
        return nullptr;
    }

    static const char runFunctionSource[] = R"JS(
        ((globals, source) => {
            const target = globalThis, evaluate = eval, stringify = JSON.stringify;
            const define = Object.defineProperty;
            for (const key of Object.keys(globals))
                define(target, key, {value: globals[key], writable: true, configurable: true});
            const json = stringify(evaluate(source), (key, value) => {
                if (value && typeof value.then === 'function')
                    throw new TypeError('Script result must be JSON');
                return value;
            });
            if (json === undefined) throw new TypeError('Script result must be JSON');
            return json;
        })
    )JS";
    state.started = Clock::now();
    if (checkStop(&state)) {
        if (!env->ExceptionCheck()) throwStopException(env, state);
        return nullptr;
    }
    ScopedValue runFunctionValue(context.get(), JS_Eval(
        context.get(), runFunctionSource, sizeof(runFunctionSource) - 1,
        "spider-eval.js", JS_EVAL_TYPE_GLOBAL));
    if (JS_IsException(runFunctionValue.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    ScopedValue sourceString(context.get(), JS_NewStringLen(
        context.get(), source.data(), source.size()));
    if (JS_IsException(sourceString.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    JSValue runArguments[] = {globals.get(), sourceString.get()};
    if (checkStop(&state)) {
        if (!env->ExceptionCheck()) throwStopException(env, state);
        return nullptr;
    }
    ScopedValue result(context.get(), JS_Call(
        context.get(), runFunctionValue.get(), JS_UNDEFINED, 2, runArguments));
    if (env->ExceptionCheck()) return nullptr;
    if (JS_IsException(result.get())) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    if (checkStop(&state)) {
        if (!env->ExceptionCheck()) throwStopException(env, state);
        return nullptr;
    }

    size_t resultLength = 0;
    const char* resultUtf8 = JS_ToCStringLen(context.get(), &resultLength, result.get());
    if (resultUtf8 == nullptr) {
        throwQuickJsException(env, context.get(), state);
        return nullptr;
    }
    jstring javaResult = newJavaUtf8String(env, state, resultUtf8, resultLength);
    JS_FreeCString(context.get(), resultUtf8);
    return javaResult;
}
