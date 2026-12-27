package com.hurghadanav.app.util

import com.hurghadanav.app.data.PoiItem
import kotlin.math.abs
import kotlin.math.min

/**
 * Fast, battery-free offline fuzzy search engine tailored for Egyptian Arabic & English Hurghada names:
 * - Tolerates missing/extra "ال" ("مينا" matches "الميناء", "سقالة" matches "السقالة")
 * - Tolerates Arabic typos & letter variants (ء، ة/ه، ي/ى، ض/د، ص/س، ط/ت، ق/ك)
 * - Bridges Arabic queries to English-only OSM places via phonetic consonant skeletons & synonyms
 * - Precomputed phonetic/script metadata per token for instant typing responsiveness
 * - Thread-safe immutable static index cached separately from dynamic saved places (zero stale results!)
 */
object SearchEngine {

    // Bridges common Egyptian Arabic Hurghada words to English-only OSM names (0 extra map size!)
    private val vocabSynonyms: Map<String, List<String>> = mapOf(
        "مكتبه" to listOf("library"),
        "مصر" to listOf("misr", "egypt"),
        "عامه" to listOf("public", "general"),
        "نادي" to listOf("club", "sporting"),
        "رياضي" to listOf("sporting", "sports"),
        "غردقه" to listOf("hurghada"),
        "غردكه" to listOf("hurghada"),
        "مستشفي" to listOf("hospital", "medical"),
        "فندك" to listOf("hotel", "resort", "inn"),
        "فندق" to listOf("hotel", "resort", "inn"),
        "منتجع" to listOf("resort", "hotel"),
        "كريه" to listOf("village", "resort"),
        "قريه" to listOf("village", "resort"),
        "موكف" to listOf("station", "bus"),
        "موقف" to listOf("station", "bus"),
        "محطه" to listOf("station", "bus"),
        "مسجد" to listOf("mosque", "masjid"),
        "جامع" to listOf("mosque", "masjid"),
        "كنيسه" to listOf("church"),
        "مطار" to listOf("airport"),
        "مول" to listOf("mall", "center", "centre", "plaza"),
        "سيتي" to listOf("city"),
        "سنتر" to listOf("center", "centre"),
        "ميجا" to listOf("mega"),
        "سوك" to listOf("market", "souk", "bazaar"),
        "سوق" to listOf("market", "souk", "bazaar"),
        "شاتئ" to listOf("beach"),
        "شاطئ" to listOf("beach"),
        "شاتي" to listOf("beach"),
        "بنزينه" to listOf("fuel", "gas", "petrol", "mobil", "total", "chillout", "wataniya"),
        "سيدليه" to listOf("pharmacy"),
        "صيدليه" to listOf("pharmacy"),
        "مدرسه" to listOf("school"),
        "جامعه" to listOf("university"),
        "كليه" to listOf("college", "faculty"),
        "ميدان" to listOf("square", "roundabout"),
        "شارع" to listOf("street", "road"),
        "بحر" to listOf("bahr", "sea"),
        "دهار" to listOf("dahar"),
        "سكاله" to listOf("sakkala", "sakala", "saqqala"),
        "سقاله" to listOf("sakkala", "sakala", "saqqala"),
        "كوثر" to listOf("kawther", "kawthar", "kawsar"),
        "كوسر" to listOf("kawther", "kawthar", "kawsar"),
        "احياء" to listOf("ahyaa", "ahya"),
        "ممشى" to listOf("mamsha", "promenade"),
        "ممشي" to listOf("mamsha", "promenade"),
        "ميناء" to listOf("mina", "marina", "port"),
        "مينا" to listOf("mina", "marina", "port"),
        "مارينا" to listOf("marina"),
        "عربيه" to listOf("arabia"),
        "عرابيا" to listOf("arabia"),
        "مبارك" to listOf("mubarak"),
        "هدبه" to listOf("hadaba"),
        "هضبه" to listOf("hadaba"),
        "وفاء" to listOf("wafaa"),
        "نصر" to listOf("nasr"),
        "سلام" to listOf("salam"),
        "شيري" to listOf("sherry", "shery"),
        "جونه" to listOf("gouna"),
        "حشيش" to listOf("hasheesh"),
        "سهل" to listOf("sahl"),
        "مكادي" to listOf("makadi"),
        "اكواريوم" to listOf("aquarium"),
        "جفتون" to listOf("giftun"),
        "اسبلانادا" to listOf("esplanada"),
        "انتركونتيننتال" to listOf("intercontinental"),
        "سينزو" to listOf("senzo"),
        "كارفور" to listOf("carrefour"),
        "شيراتون" to listOf("sheraton"),
        "هيلتون" to listOf("hilton"),
        "بولنج" to listOf("bowling"),
        "بنك" to listOf("bank"),
        "بريد" to listOf("post"),
        "شرطه" to listOf("police"),
        "كسم" to listOf("police", "station"),
        "محكمه" to listOf("court"),
        "حديكه" to listOf("park", "garden"),
        "مطعم" to listOf("restaurant"),
        "كافيه" to listOf("cafe", "coffee"),
        "ماركت" to listOf("market", "supermarket")
    )

    private class IndexedPoi(
        val item: PoiItem,
        val normAll: String,
        val looseTokens: Array<String>,
        val looseIsArabic: BooleanArray,
        val loosePhonetics: Array<String>
    )

    private class StaticIndexCache(
        val sourceListRef: List<PoiItem>,
        val sourceSize: Int,
        val indexed: List<IndexedPoi>
    )

    @Volatile
    private var staticCache: StaticIndexCache? = null

    private fun buildIndexedPoi(item: PoiItem): IndexedPoi {
        val combined = buildString {
            append(item.nameAr)
            if (item.nameEn.isNotBlank()) { append(' '); append(item.nameEn) }
            if (item.aliases.isNotBlank()) { append(' '); append(item.aliases.replace('|', ' ')) }
        }
        val norm = GeoMath.normalizeArabic(combined)
        val rawTokens = norm.split(' ').filter { it.isNotEmpty() }
        val looseList = rawTokens.map { toLooseToken(it) }.distinct()
        val looseTokens = looseList.toTypedArray()
        val looseIsArabic = BooleanArray(looseTokens.size) { i ->
            looseTokens[i].any { it in '\u0600'..'\u06FF' }
        }
        val loosePhonetics = Array(looseTokens.size) { i ->
            toPhoneticSkeleton(looseTokens[i])
        }
        return IndexedPoi(item, norm, looseTokens, looseIsArabic, loosePhonetics)
    }

    private fun getOrBuildStaticIndex(staticPois: List<PoiItem>): List<IndexedPoi> {
        val cur = staticCache
        if (cur != null && cur.sourceListRef === staticPois && cur.sourceSize == staticPois.size) {
            return cur.indexed
        }
        val built = staticPois.map { buildIndexedPoi(it) }
        staticCache = StaticIndexCache(staticPois, staticPois.size, built)
        return built
    }

    /** Convenience overload kept for callers passing a single combined list. */
    fun search(
        allItems: List<PoiItem>,
        query: String,
        userLat: Double,
        userLon: Double,
        hasUserLoc: Boolean,
        limit: Int = 55
    ): List<PoiItem> {
        val custom = ArrayList<PoiItem>()
        val staticItems = ArrayList<PoiItem>(allItems.size)
        for (item in allItems) {
            if (item.isCustomSaved) custom.add(item) else staticItems.add(item)
        }
        return searchSplit(staticItems, custom, query, userLat, userLon, hasUserLoc, limit)
    }

    /** Zero-staleness search: caches heavy static OSM POIs by reference while always indexing fresh saved places. */
    fun searchSplit(
        staticPois: List<PoiItem>,
        customSavedPois: List<PoiItem>,
        query: String,
        userLat: Double,
        userLon: Double,
        hasUserLoc: Boolean,
        limit: Int = 55
    ): List<PoiItem> {
        val normQ = GeoMath.normalizeArabic(query)
        if (normQ.isEmpty()) {
            val combined = ArrayList<PoiItem>(customSavedPois.size + staticPois.size)
            combined.addAll(customSavedPois)
            combined.addAll(staticPois)
            return combined.asSequence()
                .sortedWith(
                    compareByDescending<PoiItem> { it.isCustomSaved }
                        .thenBy { it.priority }
                        .thenBy {
                            if (hasUserLoc) GeoMath.fastDistanceMeters(userLat, userLon, it.lat, it.lon)
                            else 0f
                        }
                )
                .take(limit)
                .toList()
        }

        val staticIndexed = getOrBuildStaticIndex(staticPois)
        val customIndexed = if (customSavedPois.isEmpty()) emptyList() else customSavedPois.map { buildIndexedPoi(it) }

        val qRawTokens = normQ.split(' ').filter { it.isNotEmpty() }
        val qLooseTokens = qRawTokens.map { toLooseToken(it) }.filter { it.isNotEmpty() }
        val qIsArabic = BooleanArray(qLooseTokens.size) { i ->
            qLooseTokens[i].any { it in '\u0600'..'\u06FF' }
        }
        val qPhonTokens = qRawTokens.map { toPhoneticSkeleton(it) }

        val scored = ArrayList<Pair<Int, PoiItem>>(128)
        val requiredMatches = when {
            qLooseTokens.size <= 2 -> qLooseTokens.size
            else -> qLooseTokens.size - 1
        }

        fun scoreIndexedList(list: List<IndexedPoi>) {
            for (idx in list) {
                var score = 0

                if (idx.normAll == normQ) {
                    score += 1200
                } else if (idx.normAll.startsWith(normQ)) {
                    score += 750
                } else if (idx.normAll.contains(normQ)) {
                    score += 480
                }

                var matchedTokens = 0
                for (ti in qLooseTokens.indices) {
                    val qt = qLooseTokens[ti]
                    val qPhon = qPhonTokens.getOrElse(ti) { "" }
                    val qAr = qIsArabic[ti]
                    var bestTokScore = 0

                    for (pt in idx.looseTokens) {
                        if (pt == qt) {
                            bestTokScore = maxOf(bestTokScore, 260)
                            break
                        } else if (pt.startsWith(qt) || (qt.length >= 3 && pt.contains(qt))) {
                            bestTokScore = maxOf(bestTokScore, 190)
                        } else if (qt.length >= 4 && pt.length >= 3 && abs(pt.length - qt.length) <= 2) {
                            val maxDist = if (qt.length >= 6) 2 else 1
                            val d = boundedEditDistance(qt, pt, maxDist)
                            if (d <= maxDist) {
                                bestTokScore = maxOf(bestTokScore, 145 - d * 30)
                            }
                        }
                    }

                    if (bestTokScore < 190) {
                        val syns = vocabSynonyms[qt]
                        if (syns != null) {
                            outerSyn@ for (syn in syns) {
                                for (pt in idx.looseTokens) {
                                    if (pt == syn || pt.startsWith(syn)) {
                                        bestTokScore = maxOf(bestTokScore, 225)
                                        break@outerSyn
                                    }
                                }
                            }
                        }
                    }

                    if (bestTokScore < 130 && qPhon.length >= 3) {
                        for (ptIdx in idx.looseTokens.indices) {
                            if (qAr == idx.looseIsArabic[ptIdx]) continue
                            val pPhon = idx.loosePhonetics[ptIdx]
                            if (pPhon.length < 2) continue
                            if (pPhon == qPhon) {
                                bestTokScore = maxOf(bestTokScore, 215)
                                break
                            } else if (pPhon.startsWith(qPhon) || (qPhon.length >= 4 && pPhon.contains(qPhon))) {
                                bestTokScore = maxOf(bestTokScore, 165)
                            } else if (qPhon.length >= 4 && abs(pPhon.length - qPhon.length) <= 1) {
                                val d = boundedEditDistance(qPhon, pPhon, 1)
                                if (d <= 1) {
                                    bestTokScore = maxOf(bestTokScore, 120)
                                }
                            }
                        }
                    }

                    if (bestTokScore > 0) {
                        matchedTokens++
                        score += bestTokScore
                    }
                }

                if (matchedTokens < requiredMatches && score < 480) continue

                if (matchedTokens == qLooseTokens.size) score += 200
                if (idx.item.isCustomSaved) score += 220
                if (idx.item.priority == 1) score += 55
                else if (idx.item.priority == 2) score += 20

                if (hasUserLoc) {
                    val distKm = GeoMath.fastDistanceMeters(userLat, userLon, idx.item.lat, idx.item.lon) / 1000f
                    score += (40 - (distKm * 3f).toInt()).coerceIn(0, 40)
                }

                scored.add(score to idx.item)
            }
        }

        scoreIndexedList(customIndexed)
        scoreIndexedList(staticIndexed)

        scored.sortByDescending { it.first }
        return scored.take(limit).map { it.second }
    }

    /** Strips Arabic "ال" prefix and folds common Egyptian spelling confusions. */
    internal fun toLooseToken(token: String): String {
        var t = token
        if (t.length >= 4 && t.startsWith("ال")) {
            t = t.substring(2)
        } else if (t.length >= 4 && (t.startsWith("el") || t.startsWith("al"))) {
            t = t.substring(2)
        }
        val sb = StringBuilder(t.length)
        for (ch in t) {
            when (ch) {
                'ض' -> sb.append('د')
                'ص' -> sb.append('س')
                'ط' -> sb.append('ت')
                'ظ', 'ذ' -> sb.append('ز')
                'ق' -> sb.append('ك')
                'ث' -> sb.append('س')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** Maps both Arabic & English words into a compact consonant skeleton for cross-language matching. */
    internal fun toPhoneticSkeleton(raw: String): String {
        var s = raw
        if (s.length >= 4 && (s.startsWith("ال") || s.startsWith("el") || s.startsWith("al"))) {
            s = s.substring(2)
        }
        s = s.replace("sh", "S")
            .replace("ch", "S")
            .replace("kh", "k")
            .replace("gh", "g")
            .replace("ph", "f")
            .replace("th", "t")
            .replace("ou", "")
            .replace("oo", "")
            .replace("ee", "")
            .replace("ck", "k")

        val sb = StringBuilder(s.length)
        var prev = '\u0000'
        for (ch in s) {
            val mapped: Char = when (ch) {
                'ب' -> 'b'
                'ت', 'ط', 'ث' -> 't'
                'ج' -> 'g'
                'ح', 'ه', 'ة' -> 'h'
                'خ', 'ك', 'ق' -> 'k'
                'د', 'ض' -> 'd'
                'ذ', 'ز', 'ظ' -> 'z'
                'ر' -> 'r'
                'س', 'ص' -> 's'
                'ش' -> 'S'
                'ع', 'ا', 'و', 'ي', 'ى', 'أ', 'إ', 'آ' -> '\u0000'
                'غ' -> 'g'
                'ف' -> 'f'
                'ل' -> 'l'
                'م' -> 'm'
                'ن' -> 'n'
                'a', 'e', 'i', 'o', 'u', 'y', 'w' -> '\u0000'
                'c', 'q', 'k' -> 'k'
                'p', 'b' -> 'b'
                'v', 'f' -> 'f'
                'j', 'g' -> 'g'
                'x' -> 's'
                else -> if (ch in 'a'..'z' || ch == 'S' || ch in '0'..'9') ch else '\u0000'
            }
            if (mapped != '\u0000' && mapped != prev) {
                sb.append(mapped)
                prev = mapped
            }
        }
        return sb.toString()
    }

    private fun boundedEditDistance(a: String, b: String, maxDist: Int): Int {
        val m = a.length
        val n = b.length
        if (abs(m - n) > maxDist) return maxDist + 1
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            var rowMin = i
            val ca = a[i - 1]
            for (j in 1..n) {
                val cost = if (ca == b[j - 1]) 0 else 1
                val v = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
                curr[j] = v
                if (v < rowMin) rowMin = v
            }
            if (rowMin > maxDist) return maxDist + 1
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[n]
    }
}
