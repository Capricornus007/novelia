-keepattributes Signature,InnerClasses,EnclosingMethod
-keepclassmembers class * extends android.webkit.WebViewClient { public *; }

# 2026-11-28: R8 class merging 造成 VerifyError 的根因防護。
# R8 9.6.0-alpha09 的 horizontal class merging 會把 kotlin.Unit 的成員搬進
# Compose lambda class，但呼叫端 invoke-direct 的 this 仍是 kotlin.Unit 實例，
# 產生 'this argument not instance of' VerifyError（先是 zv/g86，後是 sx/ak6）。
# keep 住 kotlin.Unit，讓 R8 不能搬它的成員，從源頭斬斷這類崩潰。
-keep class kotlin.Unit { *; }

# Markwon 仅在对应依赖存在时检测这些可选解码器。
# 本应用使用默认位图解码器，缺失类警告仅对以下可选类定向忽略。
# https://noties.io/Markwon/docs/v4/image/#mediadecoder
-dontwarn com.caverock.androidsvg.SVG
-dontwarn com.caverock.androidsvg.SVGParseException
-dontwarn pl.droidsonroids.gif.GifDrawable
