# The page calls the bridge's methods by name.
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}
