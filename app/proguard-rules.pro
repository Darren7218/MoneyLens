-keepattributes JavascriptInterface,AnnotationDefault,Signature,InnerClasses,EnclosingMethod,LineNumberTable,SourceFile

# WebView JS Bridge
-keep class app.moneylens.MainActivity$Bridge { *; }
-keepclassmembers class app.moneylens.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}

# Android Manifest Components & Receivers
-keep public class app.moneylens.MainActivity
-keep public class app.moneylens.CaptureService
-keep public class app.moneylens.KeepAliveService
-keep public class app.moneylens.QuickEntryTileService
-keep public class app.moneylens.MoneyJob
-keep public class app.moneylens.BootReceiver
-keep public class app.moneylens.AlarmReceiver
-keep public class app.moneylens.IgnoreReceiver
-keep public class app.moneylens.MoneyWidget
-keep public class app.moneylens.MoneyWidgetCompact
-keep public class app.moneylens.MoneyWidgetInsights

# MLKit Vision & OCR JNI / Reflection
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.libraries.vision.** { *; }
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**
-dontwarn com.google.android.libraries.vision.**
-dontwarn org.codehaus.**
-dontwarn javax.annotation.**
-dontwarn android.window.OnBackInvokedCallback
-dontwarn android.window.OnBackInvokedDispatcher
