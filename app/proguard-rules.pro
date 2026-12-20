# AI Playground release R8 rules.
# The app uses explicit kotlinx.serialization serializers (the library ships
# consumer rules), Compose, Ktor and JSch. Keep reflection-sensitive SSH/crypto
# implementations and serializer metadata outlines; do not disable shrinking.

-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod

# JSch resolves SSH signature/key-exchange implementations by class-name
# strings (for example com.jcraft.jsch.bc.SignatureEd25519). Keep its adapter
# classes and bundled zlib unchanged.
-keep class com.jcraft.jsch.** { *; }
-keep class com.jcraft.jzlib.** { *; }

# JSch uses BouncyCastle adapters for Ed25519 on Android API levels whose
# platform JCE lacks it. Keep the provider implementation classes available.
-keep class org.bouncycastle.** { *; }

# Optional desktop/JVM integrations referenced by JSch, Ktor's IDE detector
# and BouncyCastle LDAP helpers are not packaged on Android. They are already
# guarded at runtime; suppress only those known missing optional classes.
-dontwarn com.sun.jna.**
-dontwarn java.lang.management.**
-dontwarn javax.naming.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**

# Serializer metadata is emitted by the Kotlin serialization compiler plugin.
# Generated serializer classes can be reached through explicit .serializer()
# calls, so preserve their generated shape and annotations.
-keep,includedescriptorclasses class **$$serializer { *; }
-keepclassmembers class **$Companion {
    kotlinx.serialization.KSerializer serializer(...);
}
