# Methods called from JavaScript must keep their names.
-keepclassmembers class app.lumen.photo.MainActivity$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
