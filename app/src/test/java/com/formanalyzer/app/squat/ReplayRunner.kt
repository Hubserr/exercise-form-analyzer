package com.formanalyzer.app.squat

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class ReplayRunner {

    private data class Frame(
        val timestampMs: Long,
        val aspectRatio: Double,
        val landmarks: List<PoseLandmarkPoint>
    )

    private val landmarkIndices = intArrayOf(
        PoseLandmarkIndex.LEFT_SHOULDER, PoseLandmarkIndex.RIGHT_SHOULDER,
        PoseLandmarkIndex.LEFT_HIP, PoseLandmarkIndex.RIGHT_HIP,
        PoseLandmarkIndex.LEFT_KNEE, PoseLandmarkIndex.RIGHT_KNEE,
        PoseLandmarkIndex.LEFT_ANKLE, PoseLandmarkIndex.RIGHT_ANKLE
    )

    private val configs: List<Pair<String, SquatAnalyzerConfig>> = listOf(
        "base" to SquatAnalyzerConfig(),
        "trunk_vel_100" to SquatAnalyzerConfig(backRoundingVelocityDegPerSec = 100.0),
        "depth_90" to SquatAnalyzerConfig(insufficientDepthKneeAngleDeg = 90.0),
        "valgus_angle_10" to SquatAnalyzerConfig(valgusByMedialShift = false, kneeValgusDeviationDeg = 10.0),
        "alpha_1.0" to SquatAnalyzerConfig(smoothingAlpha = 1.0),
        "alpha_0.3" to SquatAnalyzerConfig(smoothingAlpha = 0.3),
        "alpha_0.7" to SquatAnalyzerConfig(smoothingAlpha = 0.7),
        "no_hysteresis" to SquatAnalyzerConfig(
            descendingEntryKneeAngleDeg = 159.0,
            standingKneeAngleDeg = 160.0,
            bottomHysteresisDeg = 0.0
        ),
        "interval_0" to SquatAnalyzerConfig(minRepIntervalMs = 0L),
        "interval_500" to SquatAnalyzerConfig(minRepIntervalMs = 500L),
        "valgus_one_leg" to SquatAnalyzerConfig(valgusByMedialShift = false, valgusBothLegs = false),
        "v1_0" to SquatAnalyzerConfig(
            insufficientDepthKneeAngleDeg = 90.0,
            backRoundingVelocityDegPerSec = 100.0,
            valgusByMedialShift = false,
            valgusBothLegs = false,
            frontUseBothLegs = false,
            frontCountByHipDrop = false
        ),
        "front_angle_count" to SquatAnalyzerConfig(frontCountByHipDrop = false)
    )

    @Test
    fun replayRecordedFrames() {
        val dirPath = System.getenv("REPLAY_DIR")
        assumeTrue("REPLAY_DIR is not set", !dirPath.isNullOrBlank())
        val dir = File(dirPath!!)
        assumeTrue("REPLAY_DIR does not exist: $dirPath", dir.isDirectory)

        val files = dir.listFiles { file ->
            file.isFile && file.name.startsWith("frames_") && file.name.endsWith(".csv")
        }.orEmpty().sortedBy { it.name }
        val recordings = files.map { it.name to readFrames(it) }

        val outDir = File(dir, "out").apply { mkdirs() }
        for ((configName, config) in configs) {
            File(outDir, "$configName.csv").bufferedWriter().use { writer ->
                for ((fileName, frames) in recordings) {
                    val analyzer = SquatAnalyzer(SquatViewMode.AUTO, config)
                    for (frame in frames) {
                        val state = analyzer.processFrame(frame.landmarks, frame.timestampMs, frame.aspectRatio)
                        state.lastCompletedRep?.let {
                            writer.write(formatRep(fileName, "REP", it, state.viewMode))
                            writer.newLine()
                        }
                        state.suppressedRep?.let {
                            writer.write(formatRep(fileName, "SKIP", it, state.viewMode))
                            writer.newLine()
                        }
                    }
                }
            }
        }
    }

    private fun readFrames(file: File): List<Frame> =
        file.readLines().drop(1).filter { it.isNotBlank() }.map { parseFrame(it) }

    private fun parseFrame(line: String): Frame {
        val fields = line.split(',')
        val timestampMs = fields[0].trim().toLong()
        val aspectRatio = fields[1].trim().toDouble()
        val detected = fields.size >= 2 + landmarkIndices.size * 3 && fields[2].isNotBlank()
        if (!detected) return Frame(timestampMs, aspectRatio, emptyList())

        val points = MutableList(33) { PoseLandmarkPoint(0.0, 0.0, visibility = 0.0) }
        landmarkIndices.forEachIndexed { i, index ->
            val base = 2 + i * 3
            points[index] = PoseLandmarkPoint(
                x = fields[base].trim().toDouble(),
                y = fields[base + 1].trim().toDouble(),
                visibility = fields[base + 2].trim().toDouble()
            )
        }
        return Frame(timestampMs, aspectRatio, points)
    }

    private fun formatRep(fileName: String, type: String, rep: RepAnalysis, viewMode: SquatViewMode): String =
        String.format(
            Locale.US, "%s,%s,%d,%s,%.2f,%.2f,%.2f,%s,%.2f,%.2f,%.2f,%.4f,%.4f",
            fileName, type, rep.repNumber, viewMode.name,
            rep.minKneeAngleDeg, rep.maxTrunkLeanVelocityDegPerSec, rep.maxKneeValgusDeviationDeg,
            rep.errors.joinToString("|") { it.name },
            rep.valgusDevLeftDeg, rep.valgusDevRightDeg, rep.valgusDevChosenDeg,
            rep.medialShiftLeft, rep.medialShiftRight
        )
}
