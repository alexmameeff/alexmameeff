# Preserve diagnostic line numbers and the package-relative location of the OkHttp suffix list.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
# Stable names in saved preferences, filters and backups.
-keep enum dev.luma.** { *; }
