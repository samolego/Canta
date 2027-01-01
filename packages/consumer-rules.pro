# Hidden framework interfaces, compiled against :hiddenApiStubs (compileOnly).
# They exist at runtime in the framework but not in android.jar, so R8 would
# otherwise report them as missing classes.
-dontwarn android.content.pm.IPackageManager**
-dontwarn android.content.pm.IPackageInstaller**

# Entry point started by app_process, by name: from the :helper APK over ADB, and
# from the Android app's own APK as root.
-keep class io.github.samolego.canta.helper.Main {
    public static void main(java.lang.String[]);
}
