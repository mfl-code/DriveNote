# Android Auto rules
-keep class androidx.car.app.** { *; }
-keep interface androidx.car.app.** { *; }

# JavaMail rules
-keep class javax.mail.** { *; }
-keep class com.sun.mail.** { *; }
-dontwarn java.awt.**
-dontwarn javax.security.auth.callback.**

# Shizuku UserService rules
-keep class com.drivenote.auto.shizuku.** { *; }

