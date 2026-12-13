package com.qin.rubscanner

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import org.tensorflow.lite.support.common.ops.NormalizeOp
import org.tensorflow.lite.support.image.ImageProcessor
import org.tensorflow.lite.support.image.TensorImage
import org.tensorflow.lite.support.image.ops.ResizeOp

data class ClassificationResult(val label: String, val confidence: Float)

class MoneyClassifier(context: Context) {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    private var inputSize = 224
    private var inputDataType = DataType.FLOAT32
    var initError: String? = null
        private set

    private lateinit var imageProcessor: ImageProcessor

    init {
        try {
            val modelBuffer = FileUtil.loadMappedFile(context, "rub_money_model.tflite")
            val options = Interpreter.Options().apply { setNumThreads(4) }
            val tflite = Interpreter(modelBuffer, options)
            interpreter = tflite

            val inputTensor = tflite.getInputTensor(0)
            val shape = inputTensor.shape()
            if (shape.size >= 3) {
                inputSize = shape[1]
            }
            inputDataType = inputTensor.dataType()

            val builder = ImageProcessor.Builder()
                .add(ResizeOp(inputSize, inputSize, ResizeOp.ResizeMethod.BILINEAR))

            if (inputDataType == DataType.FLOAT32) {
                builder.add(NormalizeOp(0f, 255f))
            }
            imageProcessor = builder.build()

            labels = FileUtil.loadLabels(context, "labels.txt")
        } catch (e: Throwable) {
            initError = "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun isReady(): Boolean = interpreter != null && labels.isNotEmpty()

    fun classify(bitmap: Bitmap): ClassificationResult? {
        val tflite = interpreter ?: return null
        if (labels.isEmpty()) return null

        return try {
            var tensorImage = TensorImage(inputDataType)
            tensorImage.load(bitmap)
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

            if (maxIdx in labels.indices) {
                ClassificationResult(labels[maxIdx], maxScore)
            } else null
        } catch (e: Throwable) {
            initError = "Run error: ${e.message}"
            null
        }
    }

    fun close() {
        interpreter?.close()
    }
}
