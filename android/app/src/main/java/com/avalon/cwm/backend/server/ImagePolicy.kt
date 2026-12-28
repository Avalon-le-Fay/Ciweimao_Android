package com.avalon.cwm.backend.server

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.security.MessageDigest

internal object ImageLimits {
    const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
    const val MEMORY_BYTES = 16L * 1024 * 1024
    const val DISK_BYTES = 64L * 1024 * 1024
    const val MAX_ORIGIN_LOADS = 6
}

internal data class ImageRequestPlan(val url: HttpUrl, val widthBucket: Int?, val cacheKey: String)

/** Exact buckets only: malformed/unsupported widths share the original-image cache entry. */
internal object ImageRequestPolicy {
    fun widthParameter(values: List<String>?): String? = values?.singleOrNull()

    fun widthBucket(raw: String?): Int? = when (raw) {
        "180" -> 180
        "240" -> 240
        else -> null
    }

    fun plan(rawUrl: String, rawWidth: String?): ImageRequestPlan {
        val url = validateUrl(rawUrl.toHttpUrlOrNull() ?: throw IllegalArgumentException("Invalid URL"))
        val width = widthBucket(rawWidth)
        return ImageRequestPlan(url, width, cacheKey(rawUrl, width))
    }

    fun cacheKey(url: String, widthBucket: Int?): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$url|${widthBucket ?: 0}".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun validateUrl(url: HttpUrl): HttpUrl {
        require(url.scheme == "http" || url.scheme == "https") { "Invalid scheme" }
        require(url.username.isEmpty() && url.password.isEmpty()) { "Credentials are not allowed" }
        ImageAddressPolicy.requirePublicHost(url.host)
        return url
    }

    fun redirect(current: HttpUrl, location: String): HttpUrl =
        validateUrl(current.resolve(location) ?: throw IllegalArgumentException("Invalid redirect"))
}

/** No DNS is performed while planning; literals must be checked before OkHttp can bypass Dns. */
internal object ImageAddressPolicy {
    fun requirePublicHost(host: String) {
        val name = host.lowercase().trimEnd('.')
        if (name == "localhost" || name.endsWith(".localhost") || name == "ip6-localhost" || '%' in name) {
            throw SecurityException("Local host rejected")
        }
        if (':' in name || name.all { it in '0'..'9' || it == '.' }) {
            val literal = try {
                InetAddress.getByName(name)
            } catch (_: Exception) {
                throw SecurityException("Invalid IP literal")
            }
            if (!isPublic(literal)) throw SecurityException("Non-public IP literal rejected")
        }
    }

    fun resolve(host: String, lookup: (String) -> List<InetAddress>): List<InetAddress> {
        requirePublicHost(host)
        val addresses = lookup(host)
        if (addresses.isEmpty() || addresses.any { !isPublic(it) }) {
            throw SecurityException("Non-public address rejected")
        }
        return addresses
    }

    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        val bytes = address.address
        fun octet(index: Int) = bytes[index].toInt() and 0xff
        if (bytes.size == 4) {
            val first = octet(0)
            val second = octet(1)
            if (first == 0 || first == 10 || first == 127 || first >= 224) return false
            if (first == 100 && second in 64..127) return false
            if (first == 169 && second == 254) return false
            if (first == 172 && second in 16..31) return false
            if (first == 192 && (second == 0 || second == 168)) return false
            if (first == 198 && (second in 18..19 || second == 51 && octet(2) == 100)) return false
            if (first == 203 && second == 0 && octet(2) == 113) return false
            return true
        }
        if (bytes.size != 16) return false
        // Globally routed IPv6 only; exclude transition/documentation ranges as well.
        // Compatible IPv6/NAT64 prefixes are excluded; mapped IPv4 is checked as IPv4 by the JDK.
        if ((octet(0) and 0xe0) != 0x20) return false
        if (octet(0) == 0x20 && octet(1) == 0x02) return false // 6to4 embeds an IPv4 destination
        if (octet(0) == 0x20 && octet(1) == 0x01) {
            if (octet(2) < 2) return false // special-purpose 2001::/23 (including Teredo)
            if (octet(2) == 0x0d && octet(3) == 0xb8) return false
        }
        return true
    }
}

internal data class ImageSizePlan(val width: Int, val height: Int, val sampleSize: Int)

internal object ImageSizing {
    private const val MAX_DECODED_PIXELS = 8L * 1024 * 1024

    fun plan(sourceWidth: Int, sourceHeight: Int, bucket: Int): ImageSizePlan? {
        if (sourceWidth <= 0 || sourceHeight <= 0 || bucket !in setOf(180, 240)) return null
        val width = minOf(sourceWidth, bucket)
        val height = maxOf(1L, sourceHeight.toLong() * width / sourceWidth).toInt()
        var sample = 1
        while (sample <= Int.MAX_VALUE / 2 &&
            sourceWidth / (sample * 2) >= width && sourceHeight / (sample * 2) >= height
        ) sample *= 2
        val decodedWidth = (sourceWidth.toLong() + sample - 1) / sample
        val decodedHeight = (sourceHeight.toLong() + sample - 1) / sample
        if (decodedWidth * decodedHeight > MAX_DECODED_PIXELS) return null
        return ImageSizePlan(width, height, sample)
    }
}

/** Enforces the limit on streamed/decompressed bytes even without Content-Length. */
internal fun readImageBytes(input: InputStream, contentLength: Long): ByteArray {
    if (contentLength > ImageLimits.MAX_IMAGE_BYTES) throw IOException("Image too large")
    val output = ImageLimitedOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        if (count > 0) output.write(buffer, 0, count)
    }
    if (output.size() == 0) throw IOException("图片内容为空")
    if (contentLength >= 0 && output.size().toLong() != contentLength) throw IOException("图片内容不完整，请重试")
    return output.toByteArray()
}

internal class ImageLimitedOutputStream : ByteArrayOutputStream() {
    override fun write(value: Int) {
        if (count >= ImageLimits.MAX_IMAGE_BYTES) throw IOException("Image too large")
        super.write(value)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > ImageLimits.MAX_IMAGE_BYTES - count) throw IOException("Image too large")
        super.write(bytes, offset, length)
    }
}
