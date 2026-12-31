# Preserve WebView JavascriptInterface bridge classes (must remain public) & methods
# IMPORTANT: use -keepclasseswithmembers (NOT -keep public class *), otherwise R8 retains every
# unused public class across Media3 / AndroidX / OkHttp (+1.7 MB DEX bloat).
-keepattributes JavascriptInterface,*Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

-keep @androidx.annotation.Keep public class *

-keepclasseswithmembers public class * {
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
