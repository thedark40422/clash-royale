package app.skyshield

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import java.io.File
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * On-device object detector (TensorFlow Lite runtime via MediaPipe Tasks).
 * Default model: EfficientDet-Lite0 trained on COCO (knows "airplane", "bird", "kite" - NOT drones).
 * To detect drones/helicopters etc. put your own metadata-bearing .tflite object-detection model at
 * Android/data/app.skyshield/files/custom_model.tflite - it is used automatically instead.
 */
class Detector(ctx: Context) {
    val isCustom: Boolean
    val modelName: String
    private val od: ObjectDetector

    init {
        val custom = File(ctx.getExternalFilesDir(null), "custom_model.tflite")
        val bo = BaseOptions.builder()
        if (custom.isFile && custom.length() > 0) {
            val buf = FileInputStream(custom).use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, custom.length()) }
            bo.setModelAssetBuffer(buf)
            isCustom = true; modelName = "Custom model (custom_model.tflite)"
        } else {
            bo.setModelAssetPath("efficientdet_lite0.tflite")
            isCustom = false; modelName = "EfficientDet-Lite0 (COCO, built-in)"
        }
        val opts = ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(bo.build())
            .setRunningMode(RunningMode.IMAGE)
            .setScoreThreshold(0.25f)
            .setMaxResults(15)
            .build()
        od = ObjectDetector.createFromOptions(ctx, opts)
    }

    fun detect(bmp: Bitmap): List<Det> {
        val w = bmp.width.toFloat(); val h = bmp.height.toFloat()
        val res = od.detect(BitmapImageBuilder(bmp).build())
        val out = ArrayList<Det>()
        for (d in res.detections()) {
            val c = d.categories().firstOrNull() ?: continue
            val b = d.boundingBox()
            out += Det(c.categoryName(), c.score(), RectF(b.left / w, b.top / h, b.right / w, b.bottom / h))
        }
        return out
    }

    fun close() = od.close()
}
