-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod

# Root daemon loaded reflectively by libsu RootServerMain in app_process64
-keep class io.github.netpilot.root.AutoVpnRootService { *; }
-keep class * extends com.topjohnwu.superuser.ipc.RootService { *; }
-keep class com.topjohnwu.superuser.** { *; }

# AIDL Binder interfaces
-keep class io.github.netpilot.root.IAutoVpnRoot { *; }
-keep class io.github.netpilot.root.IAutoVpnRoot$** { *; }
-keep class io.github.netpilot.root.IRootEnvCallback { *; }
-keep class io.github.netpilot.root.IRootEnvCallback$** { *; }

# Kotlinx Serialization models & polymorphic serializers
-keep,includedescriptorclasses class io.github.netpilot.engine.** { *; }
-keepclassmembers class io.github.netpilot.engine.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
