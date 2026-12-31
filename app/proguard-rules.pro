# Preserve WebView JavascriptInterface bridge classes (must remain public) & methods
-keepattributes *Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-keep public class * {
    @android.webkit.JavascriptInterface <methods>;
}

-keepclassmembers public class * {
    @android.webkit.JavascriptInterface <methods>;
}

# Silence optional JVM TLS provider warnings from OkHttp
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

-keep class androidx.core.content.FileProvider { *; }
