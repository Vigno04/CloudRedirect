# Keep JNI classes, fields, and methods called by libcloud_redirect_android.so
-keep class com.cloudredirect.nativecore.** { *; }
-keepclassmembers class com.cloudredirect.nativecore.** { *; }

# Keep exported ContentProvider & BroadcastReceiver entrypoints
-keep class com.cloudredirect.app.bridge.CloudRedirectBridgeProvider { *; }
-keep class com.cloudredirect.app.security.AppApprovalReceiver { *; }
-keep class com.cloudredirect.app.core.SyncKeepAliveService { *; }

# OkHttp / Kotlin coroutines
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
