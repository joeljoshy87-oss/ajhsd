# Keep GoCart relay classes and Chaquopy runtime hooks
-keep class com.gocart.relay.** { *; }
-keep class com.chaquo.python.** { *; }
-dontwarn com.chaquo.python.**

# Keep Media3 RTMP DataSource reflection targets if minification is enabled
-keep class androidx.media3.datasource.rtmp.** { *; }
