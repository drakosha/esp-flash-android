-keep class io.github.drakosha.espflash.JsBridge { *; }
-keepclassmembers class io.github.drakosha.espflash.JsBridge {
    @android.webkit.JavascriptInterface <methods>;
}
