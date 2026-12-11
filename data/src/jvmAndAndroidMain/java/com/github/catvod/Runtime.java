// SPDX-License-Identifier: GPL-3.0-only
// 来源：FongMi/TV cdc311120b03c310f8b475ae89108b6e178a052d catvod/src/main/java/com/github/catvod/Runtime.java
package com.github.catvod;

import android.app.Activity;
import android.content.Context;

import com.github.catvod.utils.Task;
import io.legado.app.help.compat.CatVodRuntimeHosts;

import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

public class Runtime {

    private volatile Supplier<Activity> activity;
    private volatile Consumer<String> toast;
    private volatile BiFunction<String, Function<String, CompletableFuture<String>>, CompletableFuture<String>> dialog;
    private volatile boolean activitySet;
    private volatile boolean toastSet;
    private volatile boolean dialogSet;
    private WeakReference<Context> context;

    private static Runtime get() {
        return Loader.INSTANCE;
    }

    public static void set(Context context) {
        get().context = new WeakReference<>(context);
        Init.set(context);
    }

    public static Context context() {
        return get().context == null ? CatVodRuntimeHosts.get().getAppContext() : get().context.get();
    }

    public static void setActivity(Supplier<Activity> activity) {
        get().activity = activity;
        get().activitySet = true;
    }

    public static Activity activity() {
        Runtime runtime = get();
        Activity activity = runtime.activitySet
                ? runtime.activity == null ? null : runtime.activity.get()
                : CatVodRuntimeHosts.get().activity();
        return activity == null || activity.isFinishing() || activity.isDestroyed() ? null : activity;
    }

    public static void setToast(Consumer<String> toast) {
        get().toast = toast;
        get().toastSet = true;
    }

    public static void toast(String text) {
        Runtime runtime = get();
        if (runtime.toastSet) runtime.toast.accept(text);
        else CatVodRuntimeHosts.get().toast(text);
    }

    public static void setDialog(BiFunction<String, Function<String, CompletableFuture<String>>, CompletableFuture<String>> dialog) {
        get().dialog = dialog;
        get().dialogSet = true;
    }

    public static CompletableFuture<String> dialog(String options, Function<String, CompletableFuture<String>> callback) {
        Runtime runtime = get();
        if (!runtime.dialogSet) return CatVodRuntimeHosts.get().dialog(options, callback);
        if (runtime.dialog == null) return Task.failedFuture(new UnsupportedOperationException("Dialog requires a compatible App"));
        return runtime.dialog.apply(options, callback);
    }

    private static class Loader {
        static volatile Runtime INSTANCE = new Runtime();
    }
}
