package com.htmlwidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

object HtmlRenderer {

    /**
     * Render mantığı:
     * 1. WebView'ı BÜYÜK bir sanal alanda render et (scroll+içerik tamamı görünsün)
     * 2. zoom=80 ise sayfa %80 boyutunda görünsün demek → viewport büyür
     *    Formül: virtualW = widgetW / (zoom/100), virtualH = widgetH / (zoom/100)
     * 3. scrollX/Y: zoom uygulandıktan sonraki piksel koordinatı
     *    (Kullanıcı önizlemede zoom ile küçültülmüş sayfada bir yer seçiyor)
     * 4. virtualScrollX = scrollX / (zoom/100) — sayfanın gerçek koordinatına çevir
     * 5. O noktadan virtualW x virtualH kes → widget boyutuna scale et
     */
    fun render(
        ctx: Context,
        uri: String,
        widgetWPx: Int,  // widget gerçek piksel genişliği
        widgetHPx: Int,  // widget gerçek piksel yüksekliği
        scrollX: Int,    // kullanıcının seçtiği X (zoom-aware, önizleme koordinatı)
        scrollY: Int,    // kullanıcının seçtiği Y (zoom-aware, önizleme koordinatı)
        zoom: Int,       // 10-500 yüzde
        delayMs: Long,
        onDone: (Bitmap?) -> Unit
    ) {
        Handler(Looper.getMainLooper()).post {
            try {
                val scale = zoom / 100f

                // Sayfanın zoom uygulanmamış koordinatlarına çevir
                val realScrollX = (scrollX / scale).toInt().coerceAtLeast(0)
                val realScrollY = (scrollY / scale).toInt().coerceAtLeast(0)

                // WebView ne kadar büyük görünmeli?
                // zoom=80 → sayfa %80 küçük → daha fazla içerik sığar
                val virtualW = (widgetWPx / scale).toInt().coerceAtLeast(100)
                val virtualH = (widgetHPx / scale).toInt().coerceAtLeast(100)

                // Toplam render alanı: scroll konumu + görünüm alanı
                val totalW = realScrollX + virtualW + 100
                val totalH = realScrollY + virtualH + 100

                val wv = WebView(ctx)
                wv.measure(
                    android.view.View.MeasureSpec.makeMeasureSpec(totalW, android.view.View.MeasureSpec.EXACTLY),
                    android.view.View.MeasureSpec.makeMeasureSpec(totalH, android.view.View.MeasureSpec.EXACTLY)
                )
                wv.layout(0, 0, totalW, totalH)

                // Şeffaf arkaplan
                wv.setBackgroundColor(Color.TRANSPARENT)

                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    loadWithOverviewMode = false
                    useWideViewPort = true
                    allowFileAccess = true
                    allowContentAccess = true
                    @Suppress("DEPRECATION") allowFileAccessFromFileURLs = true
                    @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    textZoom = 100  // Zoom'u JS ile yapıyoruz
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {

                        // Zoom'u CSS transform ile uygula — en güvenilir yöntem
                        val zoomJs = """
                            (function() {
                                document.documentElement.style.transformOrigin = '0 0';
                                document.documentElement.style.transform = 'scale(${scale})';
                                document.documentElement.style.width = '${(totalW / scale).toInt()}px';
                            })();
                        """.trimIndent()

                        Handler(Looper.getMainLooper()).postDelayed({
                            wv.evaluateJavascript(zoomJs) {
                                Handler(Looper.getMainLooper()).postDelayed({
                                    try {
                                        // Scroll'u gerçek koordinatlarda uygula
                                        wv.scrollTo(realScrollX, realScrollY)

                                        Handler(Looper.getMainLooper()).postDelayed({
                                            try {
                                                // Tam sayfayı çiz
                                                val fullBmp = Bitmap.createBitmap(totalW, totalH, Bitmap.Config.ARGB_8888)
                                                val canvas = Canvas(fullBmp)
                                                canvas.drawColor(Color.TRANSPARENT,
                                                    android.graphics.PorterDuff.Mode.CLEAR)
                                                wv.draw(canvas)
                                                wv.destroy()

                                                // Scroll konumundan widget boyutunda kes
                                                val cropX = realScrollX.coerceAtLeast(0)
                                                val cropY = realScrollY.coerceAtLeast(0)
                                                val cropW = virtualW.coerceAtMost(totalW - cropX)
                                                val cropH = virtualH.coerceAtMost(totalH - cropY)

                                                val cropped = Bitmap.createBitmap(fullBmp, cropX, cropY, cropW, cropH)
                                                fullBmp.recycle()

                                                // Widget boyutuna scale et
                                                val final = Bitmap.createScaledBitmap(cropped, widgetWPx, widgetHPx, true)
                                                if (cropped != final) cropped.recycle()

                                                onDone(final)
                                            } catch (e: Exception) {
                                                try { wv.destroy() } catch (_: Exception) {}
                                                onDone(null)
                                            }
                                        }, 200)
                                    } catch (e: Exception) {
                                        try { wv.destroy() } catch (_: Exception) {}
                                        onDone(null)
                                    }
                                }, delayMs)
                            }
                        }, 300)
                    }

                    override fun onReceivedError(view: WebView?, errorCode: Int, description: String?, failingUrl: String?) {
                        try { wv.destroy() } catch (_: Exception) {}
                        onDone(null)
                    }
                }

                // HTML yükle
                try {
                    val parsedUri = Uri.parse(uri)
                    val stream = ctx.contentResolver.openInputStream(parsedUri)
                    val html = stream?.bufferedReader()?.readText() ?: ""
                    stream?.close()
                    val basePath = parsedUri.path?.let {
                        val parent = java.io.File(it).parent
                        if (parent != null) "file://$parent/" else null
                    }
                    wv.loadDataWithBaseURL(basePath, html, "text/html", "UTF-8", null)
                } catch (e: Exception) {
                    try { wv.destroy() } catch (_: Exception) {}
                    onDone(null)
                }

            } catch (e: Exception) {
                onDone(null)
            }
        }
    }

    fun dpToPx(ctx: Context, dp: Int): Int =
        (dp * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(50)
}
