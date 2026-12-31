# HiddenApiBypass reaches ART internals through Unsafe and is not meant to be
# shrunk/renamed; keep it intact in minified release builds.
-keep class org.lsposed.hiddenapibypass.** { *; }
