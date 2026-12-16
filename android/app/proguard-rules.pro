# Keep JSch reflection-loaded crypto/compression classes intact if R8 minification is enabled.
-keep class com.jcraft.jsch.** { *; }
