-keep class io.legado.compat.quickjs.TimedScripts {
    public static java.lang.String evaluate(java.lang.String, java.lang.String);
}
-keep class app.cash.quickjs.QuickJs { public *; }
-keep class app.cash.quickjs.QuickJsException { public *; }
-keep class app.cash.zipline.QuickJsException {
    public <init>(java.lang.String, java.lang.String);
}
-keep interface app.cash.zipline.InterruptHandler {
    public boolean poll();
}
