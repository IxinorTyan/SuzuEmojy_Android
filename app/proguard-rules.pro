# SavedStateHandle serializes ImportSummary when Android saves the import screen.
# Preserve its name and full shape for state restored across app updates.
-keep class com.suzu.test.ui.import.ImportSummary { *; }

# JGit loads its localized field names reflectively from Java resource bundles.
-keep class * extends org.eclipse.jgit.nls.TranslationBundle { *; }
-dontwarn org.slf4j.impl.StaticLoggerBinder
# Optional desktop process inspection, JMX and Kerberos; cloud transport uses HTTPS token auth.
-dontwarn java.lang.ProcessHandle
-dontwarn java.lang.management.ManagementFactory
-dontwarn javax.management.**
-dontwarn org.ietf.jgss.**
-keep,allowshrinking class org.eclipse.jgit.** { *; }
