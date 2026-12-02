-keep class org.drinkless.tdlib.** { *; }
-keep class ai.onnxruntime.** { *; }
-dontwarn org.drinkless.tdlib.**

-keep class br.geracaoai.nuvem.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }

# --- leve e pequeno (R8): enxuga as bibliotecas, mas não renomeia nem mexe no código do próprio app ---
-dontobfuscate
-ignorewarnings
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,Exceptions
-keep class br.geracaoai.** { *; }
-keep class com.promolandia.** { *; }
-keep class org.drinkless.tdlib.** { *; }
-keep class org.libtorrent4j.** { *; }
-keep class fi.iki.elonen.** { *; }
-keep class rikka.shizuku.** { *; }
-keep class moe.shizuku.** { *; }
-keep class org.mozilla.geckoview.** { *; }
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
-keep class * extends androidx.work.ListenableWorker { <init>(...); }
