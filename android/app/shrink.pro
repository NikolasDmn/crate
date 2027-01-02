# Leaves out what the app doesn't use of its libraries, which is most of their code.
# The app's own code stays whole and every name stays readable, in a crash report for instance.
-keep class crate.** { *; }
-dontobfuscate
