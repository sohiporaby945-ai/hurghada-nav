package com.hurghadanav.app.util

import android.content.Intent
import com.hurghadanav.app.data.LatLon
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.regex.Pattern

sealed class ParsedLocationIntent {
    data class Coordinates(val latLon: LatLon, val label: String) : ParsedLocationIntent()
    data class NeedsWebView(val url: String, val hintLabel: String?) : ParsedLocationIntent()
    data class SearchText(val query: String, val networkHint: String? = null) : ParsedLocationIntent()
}

object LocationIntentParser {
    private const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    private const val PREVIEW_BOT_UA = "WhatsApp/2.24.16.76"
    private const val CURL_UA = "curl/8.7.1"

    private val COORD_PAIR = Pattern.compile("""(-?\d{1,2}\.\d{4,})\s*,\s*(-?\d{1,3}\.\d{4,})""")
    private val URL_PATTERN = Pattern.compile("""(https?://[^\s<>"']+)""")

    fun parseIntent(intent: Intent?): ParsedLocationIntent? {
        if (intent == null) return null

        val parts = ArrayList<String>()
        intent.dataString?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
        if (intent.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            intent.getStringExtra(Intent.EXTRA_TEXT)?.takeIf { it.isNotBlank() }?.let { parts.add(it) }
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    val ct = clip.getItemAt(i)?.text?.toString()
                    if (!ct.isNullOrBlank() && !parts.contains(ct)) parts.add(ct)
                }
            }
        }
        if (parts.isEmpty()) return null
        return parseText(parts.joinToString("\n").trim())
    }

    internal fun parseText(text: String): ParsedLocationIntent? {
        val hintName = extractHumanLabel(text)

        // 1. Direct coordinates inside text/URI (100% offline!)
        extractEgyptCoords(text)?.let { ll ->
            return ParsedLocationIntent.Coordinates(ll, hintName ?: extractUrlPlaceName(text) ?: "الموقع المستلم")
        }

        // 2. Resolve shared short link via HTTP (Preview Bot -> Desktop Chrome -> Curl)
        val urlMatcher = URL_PATTERN.matcher(text)
        var resolvedPlaceName: String? = hintName
        var shortUrlFound: String? = null
        var finalResolvedUrl: String? = null

        if (urlMatcher.find()) {
            val rawUrl = (urlMatcher.group(1) ?: "").trimEnd('.', ',', ';', ')', ']', '"', '،', '؛')
            if (rawUrl.isNotEmpty()) {
                shortUrlFound = rawUrl
                for (ua in listOf(PREVIEW_BOT_UA, DESKTOP_CHROME_UA, CURL_UA)) {
                    val (coords, pageName, lastUrl) = resolveUrlWithUa(rawUrl, ua)
                    if (!lastUrl.isNullOrBlank()) finalResolvedUrl = lastUrl
                    if (!pageName.isNullOrBlank() && resolvedPlaceName.isNullOrBlank()) {
                        resolvedPlaceName = pageName
                    }
                    if (coords != null) {
                        return ParsedLocationIntent.Coordinates(coords, shortenAddressLabel(resolvedPlaceName) ?: "الموقع المستلم")
                    }
                }
            }
        }

        // 3. Extract ?q= query parameter if present
        val qIdx = text.indexOf("q=")
        if (qIdx >= 0) {
            var q = text.substring(qIdx + 2).substringBefore("&")
            q = safeDecode(q).replace("+", " ").trim()
            if (cleanLabel(q) != null && resolvedPlaceName.isNullOrBlank()) resolvedPlaceName = cleanLabel(q)
        }

        val cleanPlace = shortenAddressLabel(resolvedPlaceName)

        // 4. If it's a Google Maps short link that resisted plain HTTP (JS redirect/consent),
        //    hand it off to MainActivity's silent 7.5-second WebView resolver!
        if (shortUrlFound != null && isGoogleMapsUrl(shortUrlFound)) {
            return ParsedLocationIntent.NeedsWebView(finalResolvedUrl ?: shortUrlFound, cleanPlace)
        }

        // 5. For URL-derived place names, try online geocoding; for plain text, prefer instant offline search first
        if (!cleanPlace.isNullOrBlank()) {
            if (shortUrlFound != null) {
                geocodeInHurghadaOnline(cleanPlace)?.let { ll ->
                    return ParsedLocationIntent.Coordinates(ll, cleanPlace)
                }
            }
            return ParsedLocationIntent.SearchText(cleanPlace, "جاري البحث عن: $cleanPlace")
        }

        if (shortUrlFound != null) {
            return ParsedLocationIntent.NeedsWebView(shortUrlFound, null)
        }
        return null
    }

    private fun isGoogleMapsUrl(url: String): Boolean {
        val low = url.lowercase()
        return low.contains("goo.gl") || low.contains("google.com/maps") ||
            low.contains("maps.google.") || low.contains("g.page") || low.contains("share.google")
    }

    private data class HttpResolveResult(
        val coords: LatLon?,
        val placeName: String?,
        val finalUrl: String?
    )

    private fun resolveUrlWithUa(startUrl: String, userAgent: String): HttpResolveResult {
        var current = startUrl
        var bestName: String? = extractUrlPlaceName(startUrl)

        try {
            for (hop in 0..8) {
                extractEgyptCoords(current)?.let { ll ->
                    return HttpResolveResult(ll, bestName ?: extractUrlPlaceName(current), current)
                }
                if (bestName.isNullOrBlank()) {
                    bestName = extractUrlPlaceName(current)
                }

                if (current.contains("consent.google.") && current.contains("continue=")) {
                    val cont = current.substringAfter("continue=").substringBefore("&")
                    val decodedCont = safeDecode(cont)
                    if (decodedCont.startsWith("http")) {
                        current = decodedCont
                        continue
                    }
                }

                val conn = URL(current).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", userAgent)
                conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.9")
                conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9,ar;q=0.8")
                conn.setRequestProperty(
                    "Cookie",
                    "CONSENT=YES+cb.20240101-00-p0.en+FX+999; SOCS=CAESHAgBEhJnd3NfMjAyNDAxMDEtMF9SQzIaAmVuIAEaBgiA_LyaBg"
                )

                val code = conn.responseCode
                val locHeader = conn.getHeaderField("Location")

                if (code in 300..399 && !locHeader.isNullOrBlank()) {
                    conn.disconnect()
                    current = if (locHeader.startsWith("http")) locHeader else URL(URL(current), locHeader).toString()
                    continue
                }

                val html = try {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    if (stream != null) {
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { br ->
                            val sb = StringBuilder(65536)
                            val buf = CharArray(8192)
                            var total = 0
                            while (total < 420_000) {
                                val n = br.read(buf)
                                if (n <= 0) break
                                sb.append(buf, 0, n)
                                total += n
                            }
                            sb.toString()
                        }
                    } else ""
                } catch (_: Exception) {
                    ""
                } finally {
                    conn.disconnect()
                }

                if (html.isNotEmpty()) {
                    if (bestName.isNullOrBlank()) {
                        bestName = extractHtmlTitle(html)
                    }
                    extractCoordsFromGoogleHtml(html)?.let { ll ->
                        return HttpResolveResult(ll, bestName, current)
                    }
                    // Check meta-refresh or embedded Google Maps URL
                    val unesc = unescapeHtml(html)
                    val metaUrl = Regex("""https://(?:www\.)?google\.com/maps/[^\s"'<>\\]+""").find(unesc)?.value
                    if (metaUrl != null && metaUrl != current) {
                        extractEgyptCoords(metaUrl)?.let { ll ->
                            return HttpResolveResult(ll, bestName ?: extractUrlPlaceName(metaUrl), metaUrl)
                        }
                        if (hop < 5) {
                            current = metaUrl
                            continue
                        }
                    }
                }
                break
            }
        } catch (_: Exception) { }

        return HttpResolveResult(extractEgyptCoords(current), bestName, current)
    }

    /** Public helper reused by MainActivity's silent WebView fallback! */
    fun extractCoordsFromAnyUrlOrHtml(urlOrHtml: String): LatLon? {
        extractEgyptCoords(urlOrHtml)?.let { return it }
        return extractCoordsFromGoogleHtml(urlOrHtml)
    }

    private fun extractCoordsFromGoogleHtml(html: String): LatLon? {
        val text = unescapeHtml(html)

        // Priority 1: Exact pin !3dLAT!4dLON
        Regex("""!3d(2\d\.\d{4,})!4d(3\d\.\d{4,})""").find(text)?.let { m ->
            validEgyptLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
        }

        // Priority 2: Google Maps staticmap preview (center=LAT,LON or markers=LAT,LON)
        Regex("""(?:center|markers|ll)=(2\d\.\d{4,})\s*,\s*(3\d\.\d{4,})""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                validEgyptLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
            }

        // Priority 3: Google APP_INITIALIZATION_STATE [null,null,LAT,LON]
        Regex("""\[null\s*,\s*null\s*,\s*(2\d\.\d{4,})\s*,\s*(3\d\.\d{4,})\]""").find(text)?.let { m ->
            validEgyptLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
        }

        // Priority 4: Google APP_INITIALIZATION_STATE camera/pin array [scale, LON, LAT]
        Regex("""\[\s*\d+(?:\.\d+)?\s*,\s*(3[2-6]\.\d{4,})\s*,\s*(2[5-9]\.\d{4,})\s*\]""").find(text)?.let { m ->
            validEgyptLatLon(m.groupValues[2], m.groupValues[1])?.let { return it }
        }

        // Priority 5: Any @LAT,LON or JSON lat/lng
        Regex("""@(2\d\.\d{4,})\s*,\s*(3\d\.\d{4,})""").find(text)?.let { m ->
            validEgyptLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
        }
        Regex(""""lat"\s*:\s*(2\d\.\d{4,})\s*,\s*"ln?g"\s*:\s*(3\d\.\d{4,})""").find(text)?.let { m ->
            validEgyptLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
        }

        // Priority 6: Tight Hurghada coordinate pair anywhere in Google Maps JSON payload
        Regex("""(27\.\d{5,})\s*,\s*(33\.\d{5,})""").find(text)?.let { m ->
            validHurghadaLatLon(m.groupValues[1], m.groupValues[2])?.let { return it }
        }
        Regex("""(33\.\d{5,})\s*,\s*(27\.\d{5,})""").find(text)?.let { m ->
            validHurghadaLatLon(m.groupValues[2], m.groupValues[1])?.let { return it }
        }

        return null
    }

    fun extractEgyptCoords(text: String): LatLon? {
        val decoded = unescapeHtml(safeDecode(safeDecode(text)))

        Regex("""!3d(-?\d{1,2}\.\d{3,})!4d(-?\d{1,3}\.\d{3,})""").find(decoded)?.let { d3 ->
            validEgyptLatLon(d3.groupValues[1], d3.groupValues[2])?.let { return it }
        }

        Regex("""(?:q=|ll=|destination=|center=|geo:)(-?\d{1,2}\.\d{3,})\s*,\s*(-?\d{1,3}\.\d{3,})""").find(decoded)?.let { ex ->
            validEgyptLatLon(ex.groupValues[1], ex.groupValues[2])?.let { return it }
        }

        val m = COORD_PAIR.matcher(decoded)
        while (m.find()) {
            validEgyptLatLon(m.group(1), m.group(2))?.let { return it }
        }
        return null
    }

    private fun unescapeHtml(s: String): String {
        return s
            .replace("\\u0025", "%")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("\\u003D", "=")
            .replace("\\u002c", ",")
            .replace("\\u002C", ",")
            .replace("\\x25", "%")
            .replace("\\x26", "&")
            .replace("\\x3d", "=")
            .replace("\\x3D", "=")
            .replace("\\x2c", ",")
            .replace("\\x2C", ",")
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("%252C", ",")
            .replace("%252c", ",")
            .replace("%2C", ",")
            .replace("%2c", ",")
    }

    private fun safeDecode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Exception) { s }

    private fun validEgyptLatLon(latStr: String?, lonStr: String?): LatLon? {
        val lat = latStr?.toDoubleOrNull() ?: return null
        val lon = lonStr?.toDoubleOrNull() ?: return null
        return if (lat in 22.0..32.0 && lon in 24.0..37.0) LatLon(lat, lon) else null
    }

    private fun validHurghadaLatLon(latStr: String?, lonStr: String?): LatLon? {
        val lat = latStr?.toDoubleOrNull() ?: return null
        val lon = lonStr?.toDoubleOrNull() ?: return null
        return if (lat in 26.95..27.40 && lon in 33.68..33.95) LatLon(lat, lon) else null
    }

    /** Strips noisy Egyptian postal suffixes like ", Hurghada 2, Red Sea Governorate 1972404" */
    fun shortenAddressLabel(raw: String?): String? {
        val s = cleanLabel(raw) ?: return null
        val firstPart = s.substringBefore(",").substringBefore("،").trim()
        return if (firstPart.length >= 2) firstPart.take(60) else s
    }

    private fun cleanLabel(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.length < 2) return null
        if (COORD_PAIR.matcher(s).find()) return null
        return s.take(80)
    }

    private fun extractHumanLabel(fullText: String): String? {
        val cleaned = fullText
            .replace(Regex("""https?://[^\s]+"""), "")
            .replace(Regex("""geo:[^\s]+"""), "")
            .trim()
        val firstLine = cleaned.lines().map { it.trim() }.firstOrNull { it.length >= 2 } ?: return null
        return cleanLabel(firstLine)
    }

    private fun extractUrlPlaceName(url: String): String? {
        val m = Regex("""/maps/place/([^/@?]+)""").find(url) ?: return null
        return cleanLabel(safeDecode(m.groupValues[1]).replace("+", " "))
    }

    private fun extractHtmlTitle(html: String): String? {
        val og = Regex("""property="og:title"\s+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""content="([^"]+)"\s+property="og:title"""").find(html)?.groupValues?.get(1)
            ?: Regex("""<title>([^<]+)</title>""").find(html)?.groupValues?.get(1)
            ?: return null
        val clean = og.replace(" - Google Maps", "").replace("· Google Maps", "").trim()
        return if (clean.length >= 2 && !clean.equals("Google Maps", ignoreCase = true)) clean.take(60) else null
    }

    fun geocodeInHurghadaOnline(placeName: String): LatLon? {
        val shortName = shortenAddressLabel(placeName) ?: return null
        try {
            val enc = URLEncoder.encode(shortName, "UTF-8")
            val urlStr = "https://photon.komoot.io/api/?q=$enc&lat=27.2579&lon=33.8116&limit=3"
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.setRequestProperty("User-Agent", "HurghadaNavMVP/1.9")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            conn.disconnect()
            val features = JSONObject(body).optJSONArray("features")
            if (features != null) {
                for (i in 0 until features.length()) {
                    val coords = features.getJSONObject(i).optJSONObject("geometry")?.optJSONArray("coordinates") ?: continue
                    val lon = coords.optDouble(0, 0.0)
                    val lat = coords.optDouble(1, 0.0)
                    if (lat in 26.95..27.40 && lon in 33.68..33.95) {
                        return LatLon(lat, lon)
                    }
                }
            }
        } catch (_: Exception) { }

        return try {
            val encoded = URLEncoder.encode("$shortName, Hurghada", "UTF-8")
            val urlStr = "https://nominatim.openstreetmap.org/search?format=json&limit=1&bounded=1&viewbox=33.70,27.37,33.93,26.97&q=$encoded"
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.setRequestProperty("User-Agent", "HurghadaNavMVP/1.9 (personal navigation)")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
            conn.disconnect()
            val arr = JSONArray(body)
            if (arr.length() > 0) {
                val obj = arr.getJSONObject(0)
                validHurghadaLatLon(obj.optString("lat"), obj.optString("lon"))
            } else null
        } catch (_: Exception) {
            null
        }
    }
}
