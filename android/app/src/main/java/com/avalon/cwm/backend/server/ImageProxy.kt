package com.avalon.cwm.backend.server

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.avalon.cwm.backend.core.FileTools
import fi.iki.elonen.NanoHTTPD
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

internal class ImageProxy(cacheDirectory: File) {
    private val store = ImageStore(File(cacheDirectory, "image-proxy-v1"))
    private val client = OkHttpClient.Builder()
        .dns(PublicOnlyDns)
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        // Follow redirects explicitly so every destination, including IP literals, is checked.
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor { chain ->
            ImageRequestPolicy.validateUrl(chain.request().url)
            val peer = chain.connection()?.route()?.socketAddress?.address
                ?: throw SecurityException("Missing peer address")
            if (!ImageAddressPolicy.isPublic(peer)) throw SecurityException("Non-public peer rejected")
            chain.proceed(chain.request())
        }
        .build()

    fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val plan = try {
            ImageRequestPolicy.plan(
                session.parameters["u"]?.firstOrNull().orEmpty(),
                ImageRequestPolicy.widthParameter(session.parameters["w"]),
            )
        } catch (_: SecurityException) {
            return forbidden()
        } catch (_: IllegalArgumentException) {
            return HttpSupport.error("图片 URL 无效")
        }
        val image = try {
            store.getOrLoad(plan.cacheKey) {
                thumbnail(download(plan.url), plan.widthBucket)
            }
        } catch (_: SecurityException) {
            return forbidden()
        } catch (_: Exception) {
            return HttpSupport.error("图片下载失败", HttpSupport.BAD_GATEWAY)
        }
        return HttpSupport.bytes(
            image.bytes,
            image.mimeType,
            cacheControl = "public, max-age=31536000, immutable",
        )
    }

    private fun forbidden(): NanoHTTPD.Response =
        HttpSupport.error("禁止代理本机或内网地址", NanoHTTPD.Response.Status.FORBIDDEN)

    private fun download(initialUrl: HttpUrl): ImageData {
        var url = initialUrl
        for (hop in 0..MAX_REDIRECTS) {
            ImageRequestPolicy.validateUrl(url)
            val request = Request.Builder().url(url).get().build()
            client.newCall(request).execute().use { response ->
                if (response.code in REDIRECT_CODES) {
                    if (hop == MAX_REDIRECTS) throw IOException("Too many redirects")
                    val location = response.header("Location") ?: throw IOException("Missing redirect location")
                    url = ImageRequestPolicy.redirect(url, location)
                } else {
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("Empty response")
                    val bytes = body.byteStream().use { readImageBytes(it, body.contentLength()) }
                    val mime = runCatching { FileTools.detectImage(bytes).mime }.getOrDefault("image/jpeg")
                    return ImageData(mime, bytes)
                }
            }
        }
        throw IOException("Too many redirects")
    }

    private fun thumbnail(original: ImageData, widthBucket: Int?): ImageData {
        if (widthBucket == null) return original
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(original.bytes, 0, original.bytes.size, bounds)
            val plan = ImageSizing.plan(bounds.outWidth, bounds.outHeight, widthBucket) ?: return original
            val options = BitmapFactory.Options().apply {
                inSampleSize = plan.sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val bitmap = BitmapFactory.decodeByteArray(original.bytes, 0, original.bytes.size, options)
                ?: return original
            decoded = bitmap
            // Recheck actual decoder dimensions so rounding can never cause upscaling.
            val target = ImageSizing.plan(bitmap.width, bitmap.height, widthBucket) ?: return original
            val result = if (bitmap.width != target.width || bitmap.height != target.height) {
                Bitmap.createScaledBitmap(bitmap, target.width, target.height, true).also { scaled = it }
            } else {
                bitmap
            }
            val transparent = result.hasAlpha()
            val format = if (transparent) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val output = ImageLimitedOutputStream()
            if (!result.compress(format, 82, output)) return original
            val bytes = output.toByteArray()
            if (bytes.isEmpty()) original else ImageData(if (transparent) "image/png" else "image/jpeg", bytes)
        } catch (_: Exception) {
            original
        } catch (_: OutOfMemoryError) {
            original
        } finally {
            if (scaled !== decoded) runCatching { scaled?.recycle() }
            runCatching { decoded?.recycle() }
        }
    }

    private object PublicOnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            ImageAddressPolicy.resolve(hostname) { Dns.SYSTEM.lookup(it) }
    }

    companion object {
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(300, 301, 302, 303, 307, 308)
    }
}
