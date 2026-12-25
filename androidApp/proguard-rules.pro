# The source is public, so hiding names gains nothing; kept names make crash reports readable without a mapping file.
-dontobfuscate

# ML Kit creates these by name. Its own rule keeps the classes but, since AGP 9, not their constructors: without this, reading
# a photo fails with a NullPointerException.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
