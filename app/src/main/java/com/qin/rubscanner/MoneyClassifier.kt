package com.qin.rubscanner

import android.content.Context
import android.os.SystemClock
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.support.common.FileUtil
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

data class TopPrediction(val label: String, val confidence: Float)

data class ClassificationResult(
    val label: String,
    val confidence: Float,
    val top3: List<TopPrediction> = emptyList(),
    val inferenceMs: Long = 0L,
    val probabilities: FloatArray = FloatArray(0),
    val labels: List<String> = emptyList()
)

class MoneyClassifier(context: Context) {

    private var interpreter: Interpreter? = null
    private var labels: List<String> = emptyList()
    private var inputBuffer: FloatBuffer? = null
    private var outputArray: Array<FloatArray>? = null

    var inputSize = 224
        private set
    var inputElements = 0
        private set
    var initError: String? = null
        private set

    init {
        try {
            val modelBuffer = FileUtil.loadMappedFile(context, "rub_money_model.tflite")
            val options = Interpreter.Options().apply { setNumThreads(4) }
            val tflite = Interpreter(modelBuffer, options)

            val inputTensor = tflite.getInputTensor(0)
            val shape = inputTensor.shape()
            val dataType = inputTensor.dataType()
            if (dataType != DataType.FLOAT32) {
                throw IllegalStateException("Ожидается FLOAT32-вход модели, получено $dataType")
            }
            if (shape.size < 4 || shape[3] != 3) {
                throw IllegalStateException("Ожидается вход [1,H,W,3], получено ${shape.contentToString()}")
            }
            inputSize = shape[1]
            inputElements = shape[1] * shape[2] * shape[3]

            labels = FileUtil.loadLabels(context, "labels.txt")
            if (labels.isEmpty()) throw IllegalStateException("labels.txt пуст")

            // Модель обучается на сырых пикселях [0..255]; нормализация (preprocess_input / Rescaling)
            // встроена в граф модели, поэтому масштабирование не применяем.
            inputBuffer = ByteBuffer.allocateDirect(inputElements * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            outputArray = Array(1) { FloatArray(labels.size) }
            interpreter = tflite
        } catch (e: Throwable) {
            initError = "${e.javaClass.simpleName}: ${e.message}"
        }
    }

    fun isReady(): Boolean = interpreter != null && labels.isNotEmpty()

    fun labelCount(): Int = labels.size

    /**
     * Классификация подготовленного RGB-кадра (значения 0..255, размер inputElements).
     * Входной и выходной буферы переиспользуются между кадрами.
     */
    fun classifyRgb(rgb: FloatArray): ClassificationResult? {
        val tflite = interpreter ?: return null
        val inBuf = inputBuffer ?: return null
        val outBuf = outputArray ?: return null
        if (rgb.size != inputElements) return null

        return try {
            val startTime = SystemClock.elapsedRealtime()

            inBuf.clear()
            inBuf.put(rgb)
            inBuf.rewind()
            tflite.run(inBuf, outBuf)

            val inferenceMs = SystemClock.elapsedRealtime() - startTime
            val scores = outBuf[0]

            val predictions = ArrayList<TopPrediction>(scores.size)
            for (index in scores.indices) {
                val lbl = if (index in labels.indices) labels[index] else "unknown"
                predictions.add(TopPrediction(lbl, scores[index]))
            }
            predictions.sortByDescending { pred -> pred.confidence }

            val top3List = predictions.take(3)
            val top1 = top3List.firstOrNull() ?: return null

            ClassificationResult(
                label = top1.label,
                confidence = top1.confidence,
                top3 = top3List,
                inferenceMs = inferenceMs,
                probabilities = scores.copyOf(),
                labels = labels
            )
        } catch (e: Throwable) {
            initError = "Run error: ${e.message}"
            null
        }
    }

    fun close() {
        interpreter?.close()
    }
}
