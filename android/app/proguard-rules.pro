-keepattributes *Annotation*
-keep class app.onritsu.android.data.api.** { *; }
# Glance tells widgets apart by their class and creates their actions by reflection.
-keep class app.onritsu.android.widget.** { *; }
