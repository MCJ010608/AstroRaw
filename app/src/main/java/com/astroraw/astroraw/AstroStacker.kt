package com.astroraw.astroraw

import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.util.Log
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.video.Video
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AstroStacker(private val width: Int, private val height: Int) {

    private var accumulator: Mat? = null
    private var refGray: Mat? = null
    private var frameCount = 0

    init {
        OpenCVLoader.initLocal()
    }

    fun addFrame(image: Image, result: TotalCaptureResult, chars: CameraCharacteristics): Boolean {
        try {
            val raw = rawImageToMat(image)
            val rgb16 = Mat()
            Imgproc.cvtColor(raw, rgb16, Imgproc.COLOR_BayerGR2RGB)
            raw.release()

            // Float image with black level removed and white balance applied
            val rgb = Mat()
            rgb16.convertTo(rgb, CvType.CV_32FC3)
            rgb16.release()
            Core.subtract(rgb, Scalar.all(blackLevel(chars)), rgb)
            Imgproc.threshold(rgb, rgb, 0.0, 0.0, Imgproc.THRESH_TOZERO)
            val (gainR, gainB) = whiteBalanceGains(result)
            Core.multiply(rgb, Scalar(gainR, 1.0, gainB), rgb)

            val gray = toEccGray(rgb)

            if (frameCount == 0) {
                refGray = gray
                accumulator = rgb
                frameCount = 1
                return true
            }

            val warpMatrix = Mat.eye(2, 3, CvType.CV_32F)
            val criteria = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 100, 1e-5)

            var aligned = rgb
            try {
                Video.findTransformECC(refGray, gray, warpMatrix, Video.MOTION_EUCLIDEAN, criteria, Mat())
                // Alignment ran on a downscaled image, so scale the shift back up
                warpMatrix.put(0, 2, warpMatrix.get(0, 2)[0] * ECC_SCALE)
                warpMatrix.put(1, 2, warpMatrix.get(1, 2)[0] * ECC_SCALE)
                Log.d(TAG, "Frame $frameCount shift: x=%.1f y=%.1f px".format(
                    warpMatrix.get(0, 2)[0], warpMatrix.get(1, 2)[0]))
                aligned = Mat()
                // ECC's matrix maps reference -> new frame, so it must be applied inverted
                Imgproc.warpAffine(rgb, aligned, warpMatrix, rgb.size(),
                    Imgproc.INTER_LINEAR + Imgproc.WARP_INVERSE_MAP)
            } catch (e: Exception) {
                // Alignment failed: still stack the frame unaligned (fine on a tripod)
                Log.w(TAG, "ECC failed on frame $frameCount, stacking unaligned", e)
            }

            Core.add(accumulator, aligned, accumulator)
            frameCount++

            if (aligned !== rgb) aligned.release()
            rgb.release()
            warpMatrix.release()
            gray.release()
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        }
    }

    fun saveResults(folder: File): Boolean {
        if (accumulator == null || frameCount == 0) return false
        Log.d(TAG, "Stacked $frameCount frames")

        val averaged = Mat()
        Core.divide(accumulator, Scalar.all(frameCount.toDouble()), averaged)

        // Save 16-bit TIFF
        val tiff16 = Mat()
        Core.normalize(averaged, tiff16, 0.0, 65535.0, Core.NORM_MINMAX)
        tiff16.convertTo(tiff16, CvType.CV_16UC3)
        val tiffBgr = Mat()
        Imgproc.cvtColor(tiff16, tiffBgr, Imgproc.COLOR_RGB2BGR)
        val tiffFile = File(folder, "astro_final.tiff")
        Imgcodecs.imwrite(tiffFile.absolutePath, tiffBgr)
        tiffBgr.release()
        tiff16.release()

        // Save JPEG
        val normalized = Mat()
        Core.normalize(averaged, normalized, 0.0, 255.0, Core.NORM_MINMAX)
        val jpeg8 = Mat()
        normalized.convertTo(jpeg8, CvType.CV_8UC3)
        normalized.release()
        val rgbForBitmap = Mat()
        Imgproc.cvtColor(jpeg8, rgbForBitmap, Imgproc.COLOR_RGB2RGBA)
        val bitmap = Bitmap.createBitmap(jpeg8.cols(), jpeg8.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgbForBitmap, bitmap)
        val jpgFile = File(folder, "astro_final.jpg")
        FileOutputStream(jpgFile).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 100, it) }
        bitmap.recycle()

        rgbForBitmap.release()
        jpeg8.release()
        averaged.release()
        return true
    }

    fun release() {
        accumulator?.release()
        refGray?.release()
        accumulator = null
        refGray = null
        frameCount = 0
    }

    // Sensor adds a fixed offset (black level) to every pixel; it must be removed before white balance
    private fun blackLevel(chars: CameraCharacteristics): Double {
        val pattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        return pattern?.getOffsetForIndex(0, 0)?.toDouble() ?: 64.0
    }

    // White balance gains (red, blue) relative to green, taken from the camera's own data
    private fun whiteBalanceGains(result: TotalCaptureResult): Pair<Double, Double> {
        val neutral = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        if (neutral != null && neutral.size == 3) {
            val r = neutral[0].toDouble()
            val g = neutral[1].toDouble()
            val b = neutral[2].toDouble()
            if (r > 0 && g > 0 && b > 0) {
                Log.d(TAG, "WB from neutral point: R=%.2f B=%.2f".format(g / r, g / b))
                return Pair(g / r, g / b)
            }
        }
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        if (gains != null && gains.greenEven > 0) {
            val g = gains.greenEven.toDouble()
            Log.d(TAG, "WB from color gains: R=%.2f B=%.2f".format(gains.red / g, gains.blue / g))
            return Pair(gains.red / g, gains.blue / g)
        }
        Log.d(TAG, "WB fallback")
        return Pair(2.0, 1.6)
    }

    // ECC needs a float grayscale image; downscale and blur so stars and noise don't confuse it
    private fun toEccGray(rgb: Mat): Mat {
        val gray = Mat()
        Imgproc.cvtColor(rgb, gray, Imgproc.COLOR_RGB2GRAY)
        val small = Mat()
        Imgproc.resize(gray, small,
            Size(gray.cols() / ECC_SCALE, gray.rows() / ECC_SCALE), 0.0, 0.0, Imgproc.INTER_AREA)
        gray.release()
        Imgproc.GaussianBlur(small, small, Size(5.0, 5.0), 0.0)
        Core.normalize(small, small, 0.0, 1.0, Core.NORM_MINMAX)
        return small
    }

    companion object {
        private const val TAG = "AstroStacker"
        private const val ECC_SCALE = 4.0
    }

    private fun rawImageToMat(image: Image): Mat {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        val mat = Mat(image.height, image.width, CvType.CV_16UC1)
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        for (row in 0 until image.height) {
            buffer.position(row * rowStride)
            val rowData = ByteArray(image.width * pixelStride)
            buffer.get(rowData, 0, minOf(rowData.size, buffer.remaining()))
            val shortBuffer = ByteBuffer.wrap(rowData).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val shorts = ShortArray(image.width)
            shortBuffer.get(shorts)
            mat.put(row, 0, shorts)
        }

        return mat
    }
}
