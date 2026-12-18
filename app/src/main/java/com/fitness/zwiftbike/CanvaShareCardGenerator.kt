package com.fitness.zwiftbike

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Generates high-resolution 1080x1920 (9:16) social story graphics for Instagram, Strava, and Canva.
 * Follows the LangkahFit-inspired cycling design language (DESIGN.md):
 * Deep Forest Ink #0B1510, Forest Surface #13221A, Electric Lime #C8F04A accent, Emerald status #34D399, crisp tabular numerals.
 */
object CanvaShareCardGenerator {

    private const val CARD_WIDTH = 1080
    private const val CARD_HEIGHT = 1920

    private fun pruneOldCacheFiles(dir: File, maxKeep: Int = 10) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
        if (files.size > maxKeep) {
            files.drop(maxKeep).forEach { runCatching { it.delete() } }
        }
    }

    private fun ellipsizeText(text: String, paint: Paint, maxWidth: Float): String {
        return TextUtils.ellipsize(text, TextPaint(paint), maxWidth, TextUtils.TruncateAt.END).toString()
    }

    /**
     * Renders a 1080x1920 social graphic bitmap from completed ride metrics and elevation data.
     */
    fun createStoryBitmap(
        summary: WorkoutSummary,
        routeName: String,
        routeRegion: String,
        riderWeightKg: Float,
        distanceKm: Float,
        caloriesKcal: Int,
        avgRpm: Int,
        avgBpm: Int,
        elevationWaypoints: List<GpsWaypoint> = emptyList(),
        isLiveWatchVerified: Boolean = false
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(CARD_WIDTH, CARD_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 1. Solid Deep Forest Ink Background (#0B1510)
        canvas.drawColor(Color.parseColor("#0B1510"))

        // 2. Header: App Branding & Status
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            letterSpacing = 0.12f
        }
        canvas.drawText("LAZYFITBIKE · 3D INDOOR CYCLING", 80f, 130f, headerPaint)

        // Telemetry source pill (honest labeling)
        val statusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(if (isLiveWatchVerified) "#34D399" else "#FBBF24")
            style = Paint.Style.FILL
        }
        canvas.drawCircle(80f, 180f, 10f, statusPaint)

        val statusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 26f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        val statusLabel = if (isLiveWatchVerified) "Galaxy Watch 4 Telemetry" else "Simulated / Unverified Session"
        canvas.drawText(statusLabel, 105f, 188f, statusTextPaint)

        // Date
        val dateStr = SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(Date())
        val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 24f
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText(dateStr, (CARD_WIDTH - 80).toFloat(), 188f, datePaint)

        // 3. Hero Route Title
        val routeTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F4F7F2")
            textSize = 68f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val safeRouteTitle = ellipsizeText(routeName.uppercase(Locale.US), routeTitlePaint, CARD_WIDTH - 160f)
        canvas.drawText(safeRouteTitle, 80f, 290f, routeTitlePaint)

        val regionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8F04A")
            textSize = 32f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val safeSubtitle = ellipsizeText("$routeRegion · ${summary.workoutName}", regionPaint, CARD_WIDTH - 160f)
        canvas.drawText(safeSubtitle, 80f, 345f, regionPaint)

        // 4. Hero Normalized Power Card
        val heroRect = RectF(80f, 390f, (CARD_WIDTH - 80).toFloat(), 640f)
        val heroBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#13221A")
            style = Paint.Style.FILL
        }
        val heroBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8F04A")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        canvas.drawRoundRect(heroRect, 24f, 24f, heroBgPaint)
        canvas.drawRoundRect(heroRect, 24f, 24f, heroBorderPaint)

        val heroLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 28f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("NORMALIZED POWER", 120f, 450f, heroLabelPaint)

        val heroWattsPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8F04A")
            textSize = 120f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val wattsStr = "${summary.normalizedPowerWatts}"
        canvas.drawText(wattsStr, 120f, 570f, heroWattsPaint)

        val wattsRightEdge = max(360f, 120f + heroWattsPaint.measureText(wattsStr) + 28f)
        val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F4F7F2")
            textSize = 42f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("WATTS", wattsRightEdge, 530f, unitPaint)

        val wKg = summary.normalizedPowerWatts / riderWeightKg.coerceAtLeast(40f)
        val wKgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#34D399")
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val wKgLabel = ellipsizeText(
            String.format(Locale.US, "%.1f W/kg  ·  IF %.2f", wKg, summary.intensityFactor),
            wKgPaint,
            (CARD_WIDTH - 110f) - wattsRightEdge
        )
        canvas.drawText(wKgLabel, wattsRightEdge, 580f, wKgPaint)

        // 5. 2x3 Metric Grid (honest values, "--" when no sensor samples recorded)
        val gridYStart = 680f
        val colW = (CARD_WIDTH - 160 - 20) / 2f
        val rowH = 140f

        val metrics = listOf(
            Triple("DISTANCE", String.format(Locale.US, "%.1f", distanceKm), "KM"),
            Triple("TIME", String.format(Locale.US, "%02d:%02d", summary.totalTimeSeconds / 60, summary.totalTimeSeconds % 60), "MIN"),
            Triple("TRAINING STRESS", "${summary.tss}", "TSS PTS"),
            Triple("AVG CADENCE", if (avgRpm > 0) "$avgRpm" else "--", if (avgRpm > 0) "RPM" else ""),
            Triple("AVG HEART RATE", if (avgBpm > 0) "$avgBpm" else "--", if (avgBpm > 0) "BPM" else ""),
            Triple("ENERGY BURNED", "$caloriesKcal", "KCAL")
        )

        for (i in metrics.indices) {
            val col = i % 2
            val row = i / 2
            val x = 80f + col * (colW + 20f)
            val y = gridYStart + row * (rowH + 20f)
            val rect = RectF(x, y, x + colW, y + rowH)

            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#13221A")
                style = Paint.Style.FILL
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1E3328")
                style = Paint.Style.STROKE
                strokeWidth = 2f
            }
            canvas.drawRoundRect(rect, 16f, 16f, boxPaint)
            canvas.drawRoundRect(rect, 16f, 16f, borderPaint)

            val (lbl, valStr, unit) = metrics[i]
            val mLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#A9BDB0")
                textSize = 22f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText(lbl, x + 24f, y + 42f, mLabelPaint)

            val mValPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F4F7F2")
                textSize = 50f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            canvas.drawText(valStr, x + 24f, y + 104f, mValPaint)

            if (unit.isNotEmpty()) {
                val mUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#C8F04A")
                    textSize = 24f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                }
                val valWidth = mValPaint.measureText(valStr)
                canvas.drawText(unit, x + 24f + valWidth + 12f, y + 104f, mUnitPaint)
            }
        }

        // 6. Elevation Profile Ribbon (Topographical Ribbon)
        val ribbonTop = 1180f
        val ribbonBottom = 1450f
        val ribbonRect = RectF(80f, ribbonTop, (CARD_WIDTH - 80).toFloat(), ribbonBottom)

        val ribbonBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#13221A")
            style = Paint.Style.FILL
        }
        val ribbonBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1E3328")
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawRoundRect(ribbonRect, 16f, 16f, ribbonBgPaint)
        canvas.drawRoundRect(ribbonRect, 16f, 16f, ribbonBorderPaint)

        val elevTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText("TOPOGRAPHICAL ELEVATION PROFILE", 110f, ribbonTop + 45f, elevTitlePaint)

        if (elevationWaypoints.size >= 2) {
            val path = Path()
            val fillPath = Path()
            val minEle = elevationWaypoints.minOfOrNull { it.ele }?.toFloat() ?: 0f
            val maxEle = elevationWaypoints.maxOfOrNull { it.ele }?.toFloat() ?: 100f
            val eleSpan = (maxEle - minEle).coerceAtLeast(25f)
            val totalRouteDist = elevationWaypoints.last().cumulativeDistMeters - elevationWaypoints.first().cumulativeDistMeters
            val startDist = elevationWaypoints.first().cumulativeDistMeters

            val graphL = 110f
            val graphR = (CARD_WIDTH - 110).toFloat()
            val graphT = ribbonTop + 75f
            val graphB = ribbonBottom - 30f

            val ptsCount = elevationWaypoints.size
            for (i in 0 until ptsCount) {
                val wp = elevationWaypoints[i]
                val distFrac = if (totalRouteDist > 1f) {
                    ((wp.cumulativeDistMeters - startDist) / totalRouteDist).coerceIn(0f, 1f)
                } else {
                    i.toFloat() / (ptsCount - 1)
                }
                val px = graphL + distFrac * (graphR - graphL)
                val py = graphB - ((wp.ele.toFloat() - minEle) / eleSpan) * (graphB - graphT)
                if (i == 0) {
                    path.moveTo(px, py)
                    fillPath.moveTo(px, graphB)
                    fillPath.lineTo(px, py)
                } else {
                    path.lineTo(px, py)
                    fillPath.lineTo(px, py)
                }
            }
            fillPath.lineTo(graphR, graphB)
            fillPath.close()

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(
                    0f, graphT, 0f, graphB,
                    Color.parseColor("#66C8F04A"),
                    Color.parseColor("#081F5A3A"),
                    Shader.TileMode.CLAMP
                )
                style = Paint.Style.FILL
            }
            canvas.drawPath(fillPath, fillPaint)

            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#C8F04A")
                style = Paint.Style.STROKE
                strokeWidth = 4f
            }
            canvas.drawPath(path, strokePaint)
        } else {
            val emptyElevPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#A9BDB0")
                textSize = 26f
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText(
                "No route elevation profile available",
                CARD_WIDTH / 2f,
                (ribbonTop + ribbonBottom) / 2f + 18f,
                emptyElevPaint
            )
        }

        // 7. Achievement Badge / Star Compliance Card
        val badgeY = 1490f
        val badgeRect = RectF(80f, badgeY, (CARD_WIDTH - 80).toFloat(), badgeY + 160f)
        val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1F5A3A")
            style = Paint.Style.FILL
        }
        val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8F04A")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        canvas.drawRoundRect(badgeRect, 20f, 20f, badgeBgPaint)
        canvas.drawRoundRect(badgeRect, 20f, 20f, badgeBorderPaint)

        val badgeTitle = when {
            summary.detectedFtpWatts != null -> "NEW ESTIMATED FTP: ${summary.detectedFtpWatts} W"
            summary.maxStarsPossible > 0 -> "TARGET COMPLIANCE: ${summary.overallCompliancePercent.roundToInt()}% (${summary.totalStarsEarned}/${summary.maxStarsPossible} STARS)"
            else -> "RIDE SESSION SUMMARY"
        }
        val badgeTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#C8F04A")
            textSize = 34f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        canvas.drawText(ellipsizeText(badgeTitle, badgeTitlePaint, CARD_WIDTH - 240f), 120f, badgeY + 68f, badgeTitlePaint)

        val badgeSub = when {
            summary.detectedFtpWatts != null -> {
                val delta = summary.detectedFtpWatts - summary.previousFtpWatts
                val deltaText = if (delta >= 0) "+${delta}W" else "${delta}W"
                "Changed by $deltaText from previous ${summary.previousFtpWatts}W FTP baseline"
            }
            summary.maxStarsPossible > 0 ->
                "${summary.totalStarsEarned} of ${summary.maxStarsPossible} stars earned across completed intervals"
            else ->
                "Free ride telemetry recorded with Coggan NP, IF, and TSS metrics"
        }
        val badgeSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F4F7F2")
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        canvas.drawText(ellipsizeText(badgeSub, badgeSubPaint, CARD_WIDTH - 240f), 120f, badgeY + 115f, badgeSubPaint)

        // 8. Footer Branding
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A9BDB0")
            textSize = 24f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText("LAZYFITBIKE · THREE.JS 3D CYCLING COCKPIT", CARD_WIDTH / 2f, 1780f, footerPaint)
        canvas.drawText("SHARED TELEMETRY STORY CARD", CARD_WIDTH / 2f, 1820f, footerPaint)

        return bitmap
    }

    fun generateStoryCardFile(
        context: Context,
        summary: WorkoutSummary,
        routeName: String,
        routeRegion: String,
        riderWeightKg: Float,
        distanceKm: Float,
        caloriesKcal: Int,
        avgRpm: Int,
        avgBpm: Int,
        elevationWaypoints: List<GpsWaypoint> = emptyList(),
        isLiveWatchVerified: Boolean = false
    ): File? {
        return runCatching {
            val bitmap = createStoryBitmap(
                summary = summary,
                routeName = routeName,
                routeRegion = routeRegion,
                riderWeightKg = riderWeightKg,
                distanceKm = distanceKm,
                caloriesKcal = caloriesKcal,
                avgRpm = avgRpm,
                avgBpm = avgBpm,
                elevationWaypoints = elevationWaypoints,
                isLiveWatchVerified = isLiveWatchVerified
            )
            try {
                val dir = File(context.cacheDir, "rides").apply { mkdirs() }
                pruneOldCacheFiles(dir, maxKeep = 9)
                val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val file = File(dir, "LazyFitBike_Story_${timeStamp}.png")
                FileOutputStream(file).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                }
                file
            } finally {
                bitmap.recycle()
            }
        }.getOrNull()
    }

    fun shareStoryCardFile(context: Context, file: File, routeName: String): Boolean {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "image/png"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "LazyFitBike Ride Story: $routeName")
                putExtra(Intent.EXTRA_TEXT, "Completed $routeName on LazyFitBike")
                clipData = ClipData.newRawUri(null, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }

            val chooser = Intent.createChooser(shareIntent, "Share Ride Card (Instagram / Canva / WhatsApp)").apply {
                if (context !is Activity) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            }
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    /**
     * Generates a 1080x1920 PNG file and launches the Android Share Sheet for Instagram / WhatsApp / Strava.
     */
    fun generateAndShareStoryCard(
        context: Context,
        summary: WorkoutSummary,
        routeName: String,
        routeRegion: String,
        riderWeightKg: Float,
        distanceKm: Float,
        caloriesKcal: Int,
        avgRpm: Int,
        avgBpm: Int,
        elevationWaypoints: List<GpsWaypoint> = emptyList(),
        isLiveWatchVerified: Boolean = false
    ): File? {
        val file = generateStoryCardFile(
            context, summary, routeName, routeRegion, riderWeightKg, distanceKm, caloriesKcal, avgRpm, avgBpm, elevationWaypoints, isLiveWatchVerified
        ) ?: return null
        return if (shareStoryCardFile(context, file, routeName)) file else null
    }
}
