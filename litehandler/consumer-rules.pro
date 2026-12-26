# createHandlerFromClass() looks up this constructor reflectively.
# Rules are embedded in the AAR and applied automatically by consumers.
-keepclasseswithmembers,allowoptimization class * extends io.github.soloong.litehandler.LightHandler {
    <init>(android.os.Handler, android.os.Handler$Callback, io.github.soloong.litehandler.ShareHandlerThread, java.lang.String);
}
