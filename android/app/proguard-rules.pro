# 主 App release 压缩（R8）的项目专用保留规则；只写库自带规则未覆盖、且确有反射或缺失引用的场景。

# OverlayLifecycle.attachOverlayViewTreeOwners 按类名反射调用三个 ViewTree*.set 静态方法，
# 为悬浮窗 ComposeView 注入 owner；不保留会被 R8 改名或内联，反射静默失败后悬浮窗崩溃。
-keep class androidx.lifecycle.ViewTreeLifecycleOwner {
    public static void set(android.view.View, androidx.lifecycle.LifecycleOwner);
}
-keep class androidx.lifecycle.ViewTreeViewModelStoreOwner {
    public static void set(android.view.View, androidx.lifecycle.ViewModelStoreOwner);
}
-keep class androidx.savedstate.ViewTreeSavedStateRegistryOwner {
    public static void set(android.view.View, androidx.savedstate.SavedStateRegistryOwner);
}

# Tink 只用到 subtle.X25519（Android 11 回退）。其 jar 不带 R8 规则，KeysDownloader 等未用到的类
# 引用了可选依赖 google-http-client 与仅编译期注解，缺类时 R8 会报错，这里显式忽略。
-dontwarn com.google.api.client.**
-dontwarn org.joda.time.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**

# Shizuku 在 shell 进程里按类名加载用户服务并反射调用无参构造，App 自身没有直接引用构造函数。
-keep class dev.aiauto.android.displayhost.DisplayHostUserService {
    public <init>();
}

# kotlinx.serialization、CameraX、Compose 均随 AAR/JAR 自带 consumer 规则，无需在此重复。
# 崩溃堆栈可用同次构建的 build/outputs/mapping/release/mapping.txt 还原，保留行号便于定位。
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
