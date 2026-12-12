package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.image.ops.ResizeOp

data class ClassificationResult(val label: String, val confidence: Float)

class MoneyClassifier(context: Context) {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    private val inputSize = 224

    // Без NormalizeOp, так как MobileNetV3Small обучен с include_preprocessing=True (0..255)
    private val imageProcessor = ImageProcessor.Builder()
        .add(ResizeOp(inputSize, inputSize, ResizeOp.ResizeMethod.BILINEAR))
        .build()

    init {
        try {
            val modelBuffer = FileUtil.loadMappedFile(context, "rub_money_model.tflite")
            val options = Interpreter.Options().apply { setNumThreads(4) }
            interpreter = Interpreter(modelBuffer, options)
            labels = FileUtil.loadLabels(context, "labels.txt")
        } catch (_: Exception) {
            // Если модель не найдена в assets, вернет null -> "Номинал не распознан"
        }
    }

    fun isReady(): Boolean = interpreter != null && labels.isNotEmpty()

    fun classify(bitmap: Bitmap): ClassificationResult? {
        val tflite = interpreter ?: return null
        if (labels.isEmpty()) return null

        var tensorImage = TensorImage.fromBitmap(bitmap)
        tensorImage = imageProcessor.process(tensorImage)

        val outputArray = Array(1) { FloatArray(labels.size) }
        tflite.run(tensorImage.buffer, outputArray)

        val scores = outputArray[0]
        var maxIdx = -1
        var maxScore = 0f
        for (i in scores.indices) {
            if (scores[i] > maxScore) {
                maxScore = scores[i]
                maxIdx = i
            }
        }

        return if (maxIdx in labels.indices) {
            ClassificationResult(labels[maxIdx], maxScore)
        } else null
    }

    fun close() {
        interpreter?.close()
    }
}
