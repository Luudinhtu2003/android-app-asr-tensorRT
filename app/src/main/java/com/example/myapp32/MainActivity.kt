package com.example.myapp32

import android.Manifest
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.*
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.annotation.RequiresPermission
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.myapp32.ml.Model2
import org.tensorflow.lite.DataType
import org.tensorflow.lite.support.tensorbuffer.TensorBuffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln

class MainActivity : AppCompatActivity() {
    private lateinit var selectBtn: Button
    private lateinit var resView: TextView
    private lateinit var recordingProcess: ProgressBar
    private lateinit var model: Model2

    private var isRecording = false
    private var isDecoding = false

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val REQUEST_RECORD_AUDIO = 1337

        private const val BUFFER_DURATION_SECONDS = 8
        private const val WINDOW_SECONDS = 1.75
        private val BUFFER_SIZE = SAMPLE_RATE * BUFFER_DURATION_SECONDS
    }

    private val audioBuffer = FloatArray(BUFFER_SIZE)
    private var writePos = 0
    private val handler = Handler(Looper.getMainLooper())

    private val commitBuilder = StringBuilder()
    private var lastResult = ""

    private val labels = arrayOf(
        "", "<s>", "</s>", " ", "n", "h", "t", "i", "c", "g", "a", "m", "u", "đ", "à", "o", "ư", "l",
        "v", "r", "y", "á", "b", "ô", "p", "k", "s", "ó", "ế", "ạ", "ộ", "ờ", "ả", "ê", "ệ", "d",
        "ì", "â", "ố", "ấ", "ớ", "ơ", "ề", "q", "ủ", "ể", "ợ", "ị", "ă", "ậ", "x", "í", "ầ", "e",
        "ú", "ữ", "ự", "ọ", "ã", "ứ", "ở", "ồ", "ắ", "ụ", "ò", "ừ", "ổ", "ũ", "ù", "ặ", "ỉ", "ẽ",
        "ý", "ỏ", "ử", "é", "ằ", "ĩ", "ễ", "ẩ", "ẫ", "ỗ", "ẹ", "ẻ", "ỹ", "è", "ỳ", "õ", "ẳ", "ỡ", "ẵ",
        "ỷ", "ỵ"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        model = Model2.newInstance(this)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        selectBtn = findViewById(R.id.selectBtn)
        resView = findViewById(R.id.resView)
        recordingProcess = findViewById(R.id.recordingProgress)

        selectBtn.setOnClickListener {
            if (isRecording || isDecoding) return@setOnClickListener

            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED) {

                isRecording = true
                isDecoding = true
                selectBtn.isEnabled = false
                recordingProcess.visibility = View.VISIBLE
                resView.text = ""
                commitBuilder.clear()
                lastResult = ""
                writePos = 0

                startStreamingRecording()
                startDecodingLoop()

                handler.postDelayed({
                    isRecording = false
                    waitUntilDecodedAndResetUI()
                }, (BUFFER_DURATION_SECONDS * 1000).toLong())

            } else {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    REQUEST_RECORD_AUDIO
                )
            }
        }
    }

    private fun waitUntilDecodedAndResetUI() {
        handler.postDelayed(object : Runnable {
            override fun run() {
                if (!isDecoding) {
                    writePos = 0
                    commitBuilder.clear()
                    lastResult = ""
                    selectBtn.isEnabled = true
                    recordingProcess.visibility = View.GONE
                } else {
                    handler.postDelayed(this, 100)
                }
            }
        }, 100)
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun startStreamingRecording() {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        val audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            CHANNEL_CONFIG,
            AUDIO_FORMAT,
            minBuffer
        )
        audioRecord.startRecording()

        Thread {
            val buffer = ShortArray(1024)
            while (isRecording) {
                val read = audioRecord.read(buffer, 0, buffer.size)
                for (i in 0 until read) {
                    val sample = buffer[i] / 32768.0f
                    synchronized(audioBuffer) {
                        audioBuffer[writePos % BUFFER_SIZE] = sample
                        writePos++
                    }
                }
            }
            audioRecord.stop()
            audioRecord.release()
        }.start()
    }

    private fun startDecodingLoop() {
        Thread {
            var previousDecoded = ""
            val committedText = StringBuilder()
            val maxDurationMs = 8000L
            val intervalMs = 1750L
            var elapsedTimeMs = 0L

            while (isRecording || (elapsedTimeMs < maxDurationMs && isDecoding)) {
                Thread.sleep(intervalMs)
                elapsedTimeMs += intervalMs

                val currentWritePos: Int
                synchronized(audioBuffer) {
                    currentWritePos = writePos
                }

                if (currentWritePos < SAMPLE_RATE) continue

                val input = FloatArray(currentWritePos)
                synchronized(audioBuffer) {
                    for (i in 0 until currentWritePos) {
                        input[i] = audioBuffer[i % BUFFER_SIZE]
                    }
                }

                // Chuẩn hóa
                val mean = input.average().toFloat()
                val std = input.map { (it - mean) * (it - mean) }.average().let {
                    Math.sqrt(it).toFloat().coerceAtLeast(1e-6f)
                }
                for (i in input.indices) input[i] = (input[i] - mean) / std

                val logits = runModel(input)
                val probs = softmax2D(logits)
                val currentDecoded = ctcBeamSearchDecoder(probs, labels, beamWidth = 20)

                // Kiểm tra xem decode hiện tại có bắt đầu bằng committedText không
                if (!currentDecoded.startsWith(committedText.toString())) {
                    // Nếu không, có thể model đã thay đổi quá nhiều → bỏ qua lần này
                    previousDecoded = currentDecoded
                    continue
                }

                val currRemain = currentDecoded.removePrefix(committedText.toString())
                val prevRemain = previousDecoded.removePrefix(committedText.toString())

                val newCommit = longestCommonPrefix(prevRemain, currRemain)

                if (newCommit.isNotEmpty()) {
                    handler.post {
                        committedText.append(newCommit)
                        resView.append(newCommit)
                    }
                }

                previousDecoded = currentDecoded
            }

            handler.post {
                isDecoding = false
                isRecording = false
                writePos = 0
            }
        }.start()
    }







    private fun runModel(floatInput: FloatArray): Array<FloatArray> {
        val padded = FloatArray(128000)
        val copyLen = minOf(floatInput.size, 128000)
        System.arraycopy(floatInput, 0, padded, 0, copyLen)

        val byteBuffer = ByteBuffer.allocateDirect(4 * 128000).order(ByteOrder.nativeOrder())
        for (f in padded) byteBuffer.putFloat(f)
        byteBuffer.rewind()

        val inputFeature0 = TensorBuffer.createFixedSize(intArrayOf(1, 128000, 1), DataType.FLOAT32)
        inputFeature0.loadBuffer(byteBuffer)

        val output = model.process(inputFeature0)
        val logits = output.outputFeature0AsTensorBuffer.floatArray
        return reshapeTo2D(logits, 205, labels.size)
    }

    private fun reshapeTo2D(array: FloatArray, timeSteps: Int, numClasses: Int): Array<FloatArray> {
        return Array(timeSteps) { t -> FloatArray(numClasses) { c -> array[t * numClasses + c] } }
    }

    private fun softmax2D(logits: Array<FloatArray>): Array<FloatArray> {
        return logits.map { row ->
            val max = row.maxOrNull() ?: 0f
            val exps = row.map { Math.exp((it - max).toDouble()) }
            val sum = exps.sum()
            exps.map { (it / sum).toFloat() }.toFloatArray()
        }.toTypedArray()
    }

    private fun ctcBeamSearchDecoder(
        logits: Array<FloatArray>,
        classes: Array<String>,
        beamWidth: Int = 10,
        blankIndex: Int = classes.indexOf("")
    ): String {
        data class Beam(val sequence: List<Int>, val score: Double)
        var beams = listOf(Beam(emptyList(), 0.0))
        for (t in logits.indices) {
            val newBeams = mutableMapOf<List<Int>, Double>()
            for (beam in beams) {
                for (c in logits[t].indices) {
                    val prob = logits[t][c].toDouble().coerceAtLeast(1e-8)
                    val newSeq = beam.sequence.toMutableList()
                    val last = beam.sequence.lastOrNull()
                    if (c != blankIndex && c != last) newSeq.add(c)
                    val newScore = beam.score + ln(prob)
                    val existingScore = newBeams.getOrDefault(newSeq, Double.NEGATIVE_INFINITY)
                    newBeams[newSeq] = maxOf(existingScore, newScore)
                }
            }
            beams = newBeams.entries.sortedByDescending { it.value }
                .take(beamWidth).map { Beam(it.key, it.value) }
        }
        val best = beams.maxByOrNull { it.score } ?: return ""
        return best.sequence.map { classes[it] }.joinToString("")
    }

    fun longestCommonPrefix(a: String, b: String): String {
        val minLen = minOf(a.length, b.length)
        for (i in 0 until minLen) {
            if (a[i] != b[i]) return a.substring(0, i)
        }
        return a.substring(0, minLen)
    }




    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                resView.text = "Đã cấp quyền ghi âm, nhấn lại để bắt đầu."
            } else {
                resView.text = "Yêu cầu quyền ghi âm để sử dụng ứng dụng."
            }
        }
    }

    override fun onDestroy() {
        isRecording = false
        model.close()
        super.onDestroy()
    }
}
