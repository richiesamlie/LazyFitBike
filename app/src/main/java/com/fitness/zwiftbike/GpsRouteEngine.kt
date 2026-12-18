package com.fitness.zwiftbike

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class GpsWaypoint(
    val lat: Double,
    val lon: Double,
    val ele: Double,
    val cumulativeDistMeters: Float,
    val gradePercent: Float,
    val bearingDeg: Float
)

data class GpsRoute(
    val id: String,
    val name: String,
    val region: String,
    val totalDistanceMeters: Float,
    val totalElevationGainMeters: Float,
    val waypoints: List<GpsWaypoint>
) {
    fun toCompactJsonArray(): String {
        return buildString(waypoints.size * 44 + 4) {
            append('[')
            waypoints.forEachIndexed { index, wp ->
                if (index > 0) append(',')
                append(
                    String.format(
                        Locale.US,
                        "[%.6f,%.6f,%.1f,%.1f,%.1f]",
                        wp.lat,
                        wp.lon,
                        wp.ele,
                        wp.cumulativeDistMeters,
                        wp.bearingDeg
                    )
                )
            }
            append(']')
        }
    }
}

data class InterpolatedGpsPoint(
    val lat: Double,
    val lon: Double,
    val ele: Double,
    val gradePercent: Float,
    val bearingDeg: Float,
    val curvatureNormalized: Float
)

/**
 * Real-world GPS route engine providing preset iconic routes, GPX XML import,
 * OSRM online road routing, and distance-to-coordinate interpolation.
 */
object GpsRouteEngine {

    const val GMP_SOLUTION_ID = "gmp_git_agentskills_v1"
    private const val GOOGLE_ROUTES_URL = "https://routes.googleapis.com/directions/v2:computeRoutes"
    private const val GOOGLE_ELEVATION_URL = "https://maps.googleapis.com/maps/api/elevation/json"

    @Volatile
    var googleMapsApiKey: String? = System.getProperty("GOOGLE_MAPS_API_KEY")
        ?: System.getenv("GOOGLE_MAPS_API_KEY")

    val presetRoutes: List<GpsRoute> by lazy {
        listOf(
            buildAlpeDhuezRoute(),
            buildCentralParkRoute(),
            buildMarinaBayRoute(),
            buildKintamaniBaliRoute()
        )
    }

    fun getPresetById(id: String): GpsRoute {
        return presetRoutes.firstOrNull { it.id == id } ?: presetRoutes.first()
    }

    fun haversineMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = (sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)).coerceIn(0.0, 1.0)
        val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        return r * c
    }

    fun computeBearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dLambda = Math.toRadians(lon2 - lon1)
        val y = sin(dLambda) * cos(phi2)
        val x = cos(phi1) * sin(phi2) - sin(phi1) * cos(phi2) * cos(dLambda)
        val theta = Math.toDegrees(atan2(y, x))
        return (((theta + 360.0) % 360.0)).toFloat()
    }

    fun buildRouteFromRawPoints(
        id: String,
        name: String,
        region: String,
        rawPoints: List<Triple<Double, Double, Double>>
    ): GpsRoute {
        if (rawPoints.size < 2) {
            val fallback = rawPoints.firstOrNull() ?: Triple(45.0592, 6.0358, 724.0)
            val wp = GpsWaypoint(fallback.first, fallback.second, fallback.third, 0f, 0f, 0f)
            return GpsRoute(id, name, region, 100f, 0f, listOf(wp, wp.copy(cumulativeDistMeters = 100f)))
        }

        // Densify segments longer than 40 meters for smooth 3D road and Strava 1 Hz tracking
        val densified = ArrayList<Triple<Double, Double, Double>>()
        for (i in 0 until rawPoints.size - 1) {
            val p0 = rawPoints[i]
            val p1 = rawPoints[i + 1]
            densified.add(p0)
            val segDist = haversineMeters(p0.first, p0.second, p1.first, p1.second)
            if (segDist > 40.0) {
                val steps = (segDist / 30.0).roundToInt().coerceIn(2, 60)
                for (s in 1 until steps) {
                    val t = s.toDouble() / steps.toDouble()
                    densified.add(
                        Triple(
                            p0.first + (p1.first - p0.first) * t,
                            p0.second + (p1.second - p0.second) * t,
                            p0.third + (p1.third - p0.third) * t
                        )
                    )
                }
            }
        }
        densified.add(rawPoints.last())

        val waypoints = ArrayList<GpsWaypoint>(densified.size)
        var cumDist = 0f
        var elevGain = 0f

        for (i in densified.indices) {
            val curr = densified[i]
            if (i == 0) {
                val next = densified[1]
                val dist = max(1.0, haversineMeters(curr.first, curr.second, next.first, next.second))
                val grade = (((next.third - curr.third) / dist) * 100.0).toFloat().coerceIn(-18f, 18f)
                val bearing = computeBearingDeg(curr.first, curr.second, next.first, next.second)
                waypoints.add(GpsWaypoint(curr.first, curr.second, curr.third, 0f, grade, bearing))
            } else {
                val prev = densified[i - 1]
                val segDist = haversineMeters(prev.first, prev.second, curr.first, curr.second).toFloat()
                cumDist += segDist
                val dEle = (curr.third - prev.third).toFloat()
                if (dEle > 0f) elevGain += dEle
                val grade = if (segDist > 0.5f) {
                    ((dEle / segDist) * 100f).coerceIn(-18f, 18f)
                } else {
                    waypoints.last().gradePercent
                }
                val bearing = computeBearingDeg(prev.first, prev.second, curr.first, curr.second)
                waypoints.add(
                    GpsWaypoint(
                        lat = curr.first,
                        lon = curr.second,
                        ele = curr.third,
                        cumulativeDistMeters = cumDist,
                        gradePercent = grade,
                        bearingDeg = bearing
                    )
                )
            }
        }

        return GpsRoute(
            id = id,
            name = name,
            region = region,
            totalDistanceMeters = max(1f, cumDist),
            totalElevationGainMeters = elevGain,
            waypoints = waypoints
        )
    }

    fun interpolateAtDistance(route: GpsRoute, distanceMeters: Float): InterpolatedGpsPoint {
        val pts = route.waypoints
        if (pts.isEmpty()) {
            return InterpolatedGpsPoint(45.0592, 6.0358, 724.0, 0f, 0f, 0f)
        }
        if (pts.size == 1) {
            val p = pts.first()
            return InterpolatedGpsPoint(p.lat, p.lon, p.ele, p.gradePercent, p.bearingDeg, 0f)
        }

        val total = max(1f, route.totalDistanceMeters)
        val wrappedDist = ((distanceMeters % total) + total) % total

        var lo = 0
        var hi = pts.size - 2
        var idx = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val startD = pts[mid].cumulativeDistMeters
            val endD = pts[mid + 1].cumulativeDistMeters
            if (wrappedDist < startD) {
                hi = mid - 1
            } else if (wrappedDist > endD) {
                lo = mid + 1
            } else {
                idx = mid
                break
            }
        }
        if (lo > hi) {
            idx = lo.coerceIn(0, pts.size - 2)
        }

        val w0 = pts[idx]
        val w1 = pts[(idx + 1).coerceAtMost(pts.size - 1)]
        val wNext = pts[(idx + 2).coerceAtMost(pts.size - 1)]

        val segLen = max(0.001f, w1.cumulativeDistMeters - w0.cumulativeDistMeters)
        val t = ((wrappedDist - w0.cumulativeDistMeters) / segLen).coerceIn(0f, 1f).toDouble()

        val lat = w0.lat + (w1.lat - w0.lat) * t
        val lon = w0.lon + (w1.lon - w0.lon) * t
        val ele = w0.ele + (w1.ele - w0.ele) * t
        val grade = w0.gradePercent + (w1.gradePercent - w0.gradePercent) * t.toFloat()

        // Compute normalized road curvature from bearing delta to steer the 3D road
        var deltaBearing = wNext.bearingDeg - w0.bearingDeg
        while (deltaBearing > 180f) deltaBearing -= 360f
        while (deltaBearing < -180f) deltaBearing += 360f
        val curvature = (deltaBearing / 45f).coerceIn(-1.5f, 1.5f)

        return InterpolatedGpsPoint(
            lat = lat,
            lon = lon,
            ele = ele,
            gradePercent = grade,
            bearingDeg = w1.bearingDeg,
            curvatureNormalized = curvature
        )
    }

    private const val MAX_GPX_INPUT_CHARS = 5_000_000
    private const val MAX_GPX_POINTS = 50_000

    /**
     * Parses a standard GPX 1.1 XML string into a rideable GpsRoute.
     * Supports lat/lon in any order, self-closing <trkpt .../> tags, and whitespace inside <ele>.
     */
    fun parseGpxRoute(gpxXml: String, customName: String = "Imported GPX Route"): GpsRoute? {
        if (gpxXml.isBlank() || gpxXml.length > MAX_GPX_INPUT_CHARS) return null

        val latAttrRegex = Regex("""\blat\s*=\s*["']\s*([0-9.+\-]+)\s*["']""", RegexOption.IGNORE_CASE)
        val lonAttrRegex = Regex("""\blon\s*=\s*["']\s*([0-9.+\-]+)\s*["']""", RegexOption.IGNORE_CASE)
        val eleRegex = Regex("""<ele>\s*([0-9.+\-]+)\s*</ele>""", RegexOption.IGNORE_CASE)
        val nameRegex = Regex("""<name>([^<]+)</name>""", RegexOption.IGNORE_CASE)

        val rawName = nameRegex.find(gpxXml)?.groupValues?.getOrNull(1)
        val extractedName = (rawName ?: customName)
            .replace(Regex("""[\r\n\t\u0000-\u001F\u007F]+"""), " ")
            .trim()
            .take(80)
            .ifEmpty { customName }

        val rawPoints = ArrayList<Triple<Double, Double, Double>>()
        val lowerXml = gpxXml.lowercase(Locale.US)
        var lastEle = 50.0
        var cursor = 0
        while (cursor < lowerXml.length && rawPoints.size < MAX_GPX_POINTS) {
            val openIdx = lowerXml.indexOf("<trkpt", cursor)
            if (openIdx < 0) break
            val afterTag = openIdx + 6
            if (afterTag < lowerXml.length && !lowerXml[afterTag].isWhitespace() && lowerXml[afterTag] != '>' && lowerXml[afterTag] != '/') {
                cursor = afterTag
                continue
            }
            val tagEnd = gpxXml.indexOf('>', afterTag)
            if (tagEnd < 0) break
            val isSelfClosing = tagEnd > afterTag && gpxXml[tagEnd - 1] == '/'
            val openTagHeader = gpxXml.substring(openIdx, tagEnd + 1)

            val lat = latAttrRegex.find(openTagHeader)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
            val lon = lonAttrRegex.find(openTagHeader)?.groupValues?.getOrNull(1)?.toDoubleOrNull()

            var bodyEnd = tagEnd + 1
            var ele = lastEle
            if (!isSelfClosing) {
                val closeIdx = lowerXml.indexOf("</trkpt>", tagEnd + 1)
                if (closeIdx >= 0) {
                    val body = gpxXml.substring(tagEnd + 1, closeIdx)
                    val parsedEle = eleRegex.find(body)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                        ?.takeIf { it.isFinite() }
                    if (parsedEle != null) {
                        ele = parsedEle
                        lastEle = parsedEle
                    }
                    bodyEnd = closeIdx + 8
                }
            }

            if (lat != null && lon != null &&
                lat.isFinite() && lon.isFinite() &&
                lat in -90.0..90.0 && lon in -180.0..180.0
            ) {
                rawPoints.add(Triple(lat, lon, ele))
            }
            cursor = bodyEnd
        }

        if (rawPoints.size < 2) return null
        return buildRouteFromRawPoints(
            id = "gpx_${System.currentTimeMillis()}",
            name = extractedName,
            region = "GPX Import",
            rawPoints = rawPoints
        )
    }

    /**
     * Decodes an encoded polyline string into an ordered list of (latitude, longitude) coordinates.
     * Complies with Google Maps Encoded Polyline Algorithm Format.
     */
    fun decodePolyline(encoded: String): List<Pair<Double, Double>> {
        val poly = ArrayList<Pair<Double, Double>>()
        var index = 0
        val len = encoded.length
        var lat = 0
        var lng = 0

        while (index < len) {
            var b = 0
            var shift = 0
            var result = 0
            var completeLat = false
            while (index < len) {
                b = encoded[index++].code - 63
                if (shift < 32) {
                    result = result or ((b and 0x1f) shl shift)
                }
                shift += 5
                if (b < 0x20) {
                    completeLat = true
                    break
                }
            }
            if (!completeLat) break
            val dlat = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lat += dlat

            shift = 0
            result = 0
            var completeLng = false
            while (index < len) {
                b = encoded[index++].code - 63
                if (shift < 32) {
                    result = result or ((b and 0x1f) shl shift)
                }
                shift += 5
                if (b < 0x20) {
                    completeLng = true
                    break
                }
            }
            if (!completeLng) break
            val dlng = if ((result and 1) != 0) (result shr 1).inv() else (result shr 1)
            lng += dlng

            val pLat = lat.toDouble() / 1E5
            val pLng = lng.toDouble() / 1E5
            if (pLat.isFinite() && pLng.isFinite()) {
                poly.add(Pair(pLat, pLng))
            }
        }
        return poly
    }

    /**
     * Encodes coordinates using Google Maps Encoded Polyline Algorithm Format for compact GET URLs.
     */
    fun encodePolyline(coords: List<Pair<Double, Double>>): String {
        val sb = StringBuilder(coords.size * 6)
        var prevLat = 0
        var prevLon = 0

        fun writeSignedValue(v: Int) {
            var s = if (v < 0) (v shl 1).inv() else (v shl 1)
            while (s >= 0x20) {
                sb.append(((0x20 or (s and 0x1f)) + 63).toChar())
                s = s ushr 5
            }
            sb.append((s + 63).toChar())
        }

        for ((lat, lon) in coords) {
            if (!lat.isFinite() || !lon.isFinite()) continue
            val latE5 = (lat * 1E5).roundToInt()
            val lonE5 = (lon * 1E5).roundToInt()
            writeSignedValue(latE5 - prevLat)
            writeSignedValue(lonE5 - prevLon)
            prevLat = latE5
            prevLon = lonE5
        }
        return sb.toString()
    }

    /**
     * Samples real-world elevation from the Google Maps Elevation API for a set of coordinates.
     * Appends required solution attribution solution_id=gmp_git_agentskills_v1.
     */
    suspend fun fetchGooglePathElevation(
        coords: List<Pair<Double, Double>>,
        apiKey: String
    ): List<Triple<Double, Double, Double>>? = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (coords.size < 2 || cleanKey.isEmpty()) return@withContext null
        runCatching {
            // Up to 512 points allowed per Google Maps Elevation API request; use encoded polyline for compact URLs
            val sampledCoords = if (coords.size <= 450) {
                coords
            } else {
                val step = coords.size.toDouble() / 450.0
                (0 until 450).map { coords[(it * step).toInt().coerceIn(coords.indices)] } + listOf(coords.last())
            }

            val encodedPolyline = encodePolyline(sampledCoords)
            val encodedPath = URLEncoder.encode("enc:$encodedPolyline", "UTF-8")
            val encodedKey = URLEncoder.encode(cleanKey, "UTF-8")
            val urlStr = "$GOOGLE_ELEVATION_URL?path=$encodedPath&samples=${sampledCoords.size}&key=$encodedKey&solution_id=$GMP_SOLUTION_ID"

            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "LazyFitBike-Android/${BuildConfig.VERSION_NAME}")
            }

            try {
                if (conn.responseCode !in 200..299) return@withContext null
                val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(responseText)
                if (root.optString("status") != "OK") return@withContext null
                val results = root.optJSONArray("results") ?: return@withContext null

                val pointsWithElevation = ArrayList<Triple<Double, Double, Double>>(results.length())
                for (i in 0 until results.length()) {
                    val item = results.getJSONObject(i)
                    val ele = item.optDouble("elevation", 50.0)
                    val loc = item.optJSONObject("location")
                    val lat = loc?.optDouble("lat") ?: sampledCoords.getOrNull(i)?.first ?: 0.0
                    val lng = loc?.optDouble("lng") ?: sampledCoords.getOrNull(i)?.second ?: 0.0
                    pointsWithElevation.add(Triple(lat, lng, ele))
                }
                if (pointsWithElevation.size >= 2) pointsWithElevation else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * Computes a dedicated cycling route via Google Maps Platform Routes API v2 (travelMode=BICYCLE)
     * and enriches the path with real topographical elevations via Google Maps Elevation API.
     */
    suspend fun fetchGoogleBicyclingRoute(
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        apiKey: String
    ): GpsRoute? = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext null
        runCatching {
            val requestJson = JSONObject().apply {
                put("origin", JSONObject().apply {
                    put("location", JSONObject().apply {
                        put("latLng", JSONObject().apply {
                            put("latitude", startLat)
                            put("longitude", startLon)
                        })
                    })
                })
                put("destination", JSONObject().apply {
                    put("location", JSONObject().apply {
                        put("latLng", JSONObject().apply {
                            put("latitude", endLat)
                            put("longitude", endLon)
                        })
                    })
                })
                put("travelMode", "BICYCLE")
                put("polylineQuality", "HIGH_QUALITY")
                put("internalUsageAttributionIds", JSONArray().apply {
                    put(GMP_SOLUTION_ID)
                })
            }

            val conn = (URL(GOOGLE_ROUTES_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 7000
                readTimeout = 7000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("X-Goog-Api-Key", apiKey)
                setRequestProperty("X-Goog-FieldMask", "routes.duration,routes.distanceMeters,routes.polyline.encodedPolyline")
                setRequestProperty("X-Goog-Maps-Solution-ID", GMP_SOLUTION_ID)
                setRequestProperty("User-Agent", "LazyFitBike-Android/${BuildConfig.VERSION_NAME}")
            }

            try {
                conn.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(requestJson.toString()) }

                if (conn.responseCode !in 200..299) return@withContext null
                val responseText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val root = JSONObject(responseText)
                val routes = root.optJSONArray("routes") ?: return@withContext null
                if (routes.length() == 0) return@withContext null

                val primaryRoute = routes.getJSONObject(0)
                val polylineObj = primaryRoute.optJSONObject("polyline")
                val encodedPolyline = polylineObj?.optString("encodedPolyline") ?: return@withContext null

                val decodedCoords = decodePolyline(encodedPolyline)
                if (decodedCoords.size < 2) return@withContext null

                // Query Elevation API for real topographical grades
                val pointsWithElevation = fetchGooglePathElevation(decodedCoords, apiKey)
                    ?: decodedCoords.mapIndexed { idx, pair ->
                        Triple(pair.first, pair.second, 85.0 + 15.0 * sin(idx * 0.15))
                    }

                buildRouteFromRawPoints(
                    id = "google_bike_${System.currentTimeMillis()}",
                    name = String.format(Locale.US, "Google Cycling Route (%.3f, %.3f)", startLat, startLon),
                    region = "Google Maps Platform",
                    rawPoints = pointsWithElevation
                )
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * Resolves the best available route between two coordinates:
     * 1. Google Maps Routes (Bicycle) + Elevation API if API key is present
     * 2. OSRM Online Map routing (enriched with Google Elevation when key exists)
     * 3. Fallback direct road
     */
    suspend fun fetchBestRoute(
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        customApiKey: String? = null
    ): GpsRoute? {
        val apiKey = customApiKey?.takeIf { it.isNotBlank() } ?: googleMapsApiKey?.takeIf { it.isNotBlank() }
        if (!apiKey.isNullOrBlank()) {
            val googleRoute = fetchGoogleBicyclingRoute(startLat, startLon, endLat, endLon, apiKey)
            if (googleRoute != null) return googleRoute
        }
        return fetchOsrmRoute(startLat, startLon, endLat, endLon, customApiKey = apiKey)
    }

    /**
     * Queries the public OSRM road routing server to build a road route between two map taps,
     * enriched with real Google Elevation when an API key is available.
     */
    suspend fun fetchOsrmRoute(
        startLat: Double,
        startLon: Double,
        endLat: Double,
        endLon: Double,
        customApiKey: String? = null
    ): GpsRoute? = withContext(Dispatchers.IO) {
        runCatching {
            val urlStr = String.format(
                Locale.US,
                "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson",
                startLon,
                startLat,
                endLon,
                endLat
            )
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "LazyFitBike-Android/${BuildConfig.VERSION_NAME}")
            }
            val responseText = try {
                if (conn.responseCode !in 200..299) {
                    runCatching { conn.errorStream?.close() }
                    return@withContext null
                }
                conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val root = JSONObject(responseText)
            val routes = root.optJSONArray("routes") ?: return@withContext null
            if (routes.length() == 0) return@withContext null
            val geometry = routes.getJSONObject(0).getJSONObject("geometry")
            val coords = geometry.getJSONArray("coordinates")

            val coordsList = ArrayList<Pair<Double, Double>>(coords.length())
            for (i in 0 until coords.length()) {
                val pt = coords.getJSONArray(i)
                coordsList.add(Pair(pt.getDouble(1), pt.getDouble(0))) // lat, lon
            }

            val apiKey = customApiKey?.takeIf { it.isNotBlank() } ?: googleMapsApiKey?.takeIf { it.isNotBlank() }
            val realElevations = if (!apiKey.isNullOrBlank()) {
                fetchGooglePathElevation(coordsList, apiKey)
            } else null

            val rawPoints = realElevations ?: ArrayList<Triple<Double, Double, Double>>(coordsList.size).apply {
                val denom = max(1, coordsList.size - 1).toDouble()
                for (i in coordsList.indices) {
                    val pair = coordsList[i]
                    val progress = i.toDouble() / denom
                    val syntheticEle = 45.0 + 14.0 * sin(progress * PI * 2.0) + 6.0 * sin(progress * PI * 4.0)
                    add(Triple(pair.first, pair.second, syntheticEle))
                }
            }

            if (rawPoints.size < 2) return@withContext null
            buildRouteFromRawPoints(
                id = "osrm_${System.currentTimeMillis()}",
                name = String.format(Locale.US, "Online Road (%.3f, %.3f)", startLat, startLon),
                region = if (realElevations != null) "OSRM + Google Elevation" else "OSRM Online Map",
                rawPoints = rawPoints
            )
        }.getOrNull()
    }

    private fun buildAlpeDhuezRoute(): GpsRoute {
        val pts = listOf(
            Triple(45.0592, 6.0358, 724.0),
            Triple(45.0618, 6.0394, 785.0),
            Triple(45.0655, 6.0431, 860.0),
            Triple(45.0639, 6.0485, 945.0),
            Triple(45.0688, 6.0512, 1030.0),
            Triple(45.0721, 6.0472, 1118.0),
            Triple(45.0764, 6.0538, 1210.0),
            Triple(45.0795, 6.0589, 1315.0),
            Triple(45.0832, 6.0555, 1420.0),
            Triple(45.0869, 6.0621, 1535.0),
            Triple(45.0898, 6.0664, 1670.0),
            Triple(45.0924, 6.0706, 1815.0)
        )
        return buildRouteFromRawPoints(
            id = "alpe_dhuez",
            name = "Alpe d'Huez Climb",
            region = "French Alps, FR",
            rawPoints = pts
        )
    }

    private fun buildCentralParkRoute(): GpsRoute {
        val pts = listOf(
            Triple(40.7681, -73.9819, 28.0),
            Triple(40.7712, -73.9742, 34.0),
            Triple(40.7789, -73.9665, 29.0),
            Triple(40.7882, -73.9581, 36.0),
            Triple(40.7968, -73.9518, 22.0),
            Triple(40.7992, -73.9562, 48.0), // Harlem Hill climb
            Triple(40.7915, -73.9648, 38.0),
            Triple(40.7814, -73.9729, 32.0),
            Triple(40.7725, -73.9798, 27.0),
            Triple(40.7681, -73.9819, 28.0)
        )
        return buildRouteFromRawPoints(
            id = "central_park",
            name = "Central Park Full Loop",
            region = "New York, USA",
            rawPoints = pts
        )
    }

    private fun buildMarinaBayRoute(): GpsRoute {
        val pts = listOf(
            Triple(1.2816, 103.8636, 6.0),
            Triple(1.2848, 103.8592, 8.0),
            Triple(1.2895, 103.8544, 7.0),
            Triple(1.2932, 103.8615, 12.0),
            Triple(1.2965, 103.8742, 15.0),
            Triple(1.2884, 103.8712, 9.0),
            Triple(1.2816, 103.8636, 6.0)
        )
        return buildRouteFromRawPoints(
            id = "marina_bay",
            name = "Marina Bay Circuit",
            region = "Singapore, SG",
            rawPoints = pts
        )
    }

    private fun buildKintamaniBaliRoute(): GpsRoute {
        val pts = listOf(
            Triple(-8.2415, 115.3560, 1210.0),
            Triple(-8.2320, 115.3645, 1265.0),
            Triple(-8.2210, 115.3740, 1325.0),
            Triple(-8.2095, 115.3820, 1380.0),
            Triple(-8.1980, 115.3890, 1455.0),
            Triple(-8.2120, 115.3985, 1340.0),
            Triple(-8.2285, 115.3810, 1250.0),
            Triple(-8.2415, 115.3560, 1210.0)
        )
        return buildRouteFromRawPoints(
            id = "kintamani_bali",
            name = "Kintamani Highland Loop",
            region = "Bali, Indonesia",
            rawPoints = pts
        )
    }
}
