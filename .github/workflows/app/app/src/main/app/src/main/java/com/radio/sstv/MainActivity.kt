package com.radio.sstv

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class MainActivity : AppCompatActivity() {

    private val sampleRate = 44100
    private val width = 320
    private val height = 256

    // Тайминги стандарта Martin M1 (в секундах)
    private val syncPulse = 0.004862
    private val syncPorch = 0.000572
    private val sepPulse = 0.000572
    private val channelTm = 0.146432
    private val lineTime = syncPulse + syncPorch + 3 * (channelTm + sepPulse)

    private val samplesPerLine = (lineTime * sampleRate).toInt()
    private val syncSamples = (syncPulse * sampleRate).toInt()

    private lateinit var statusText: TextView
    private lateinit var imageView: ImageView
    private lateinit var startBtn: Button
    private lateinit var saveBtn: Button

    private var bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    @Volatile private var isRunning = false
    private var workerThread: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(24, 24, 24, 24)
            setBackgroundColor(Color.parseColor("#121212"))
        }

        statusText = TextView(this).apply {
            text = "Готов к работе (режим Martin M1)\n14.230 МГц USB / 7.171 МГц LSB"
            setTextColor(Color.WHITE)
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 20)
        }

        imageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            bitmap.eraseColor(Color.BLACK)
            setImageBitmap(bitmap)
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 20, 0, 10)
        }

        startBtn = Button(this).apply {
            text = "Старт приёма"
            setOnClickListener {
                if (!isRunning) checkPermAndStart() else stopReceiver()
            }
        }

        saveBtn = Button(this).apply {
            text = "Сохранить фото"
            setOnClickListener { saveBitmapToGallery() }
        }

        btnRow.addView(startBtn)
        btnRow.addView(saveBtn)

        root.addView(statusText)
        root.addView(imageView)
        root.addView(btnRow)
        setContentView(root)
    }

    private fun checkPermAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        } else {
            startReceiver()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101 && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startReceiver()
        } else {
            Toast.makeText(this, "Нужно разрешение на аудиовход!", Toast.LENGTH_LONG).show()
        }
    }

    private fun startReceiver() {
        isRunning = true
        startBtn.text = "Стоп"
        statusText.text = "Ожидание синхроимпульса SSTV..."

        workerThread = Thread {
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return@Thread
            }
            val recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 16384)
            )

            val readBuf = ShortArray(2048)
            var audioRing = FloatArray(0)
            var currentLine = 0
            var receiving = false

            // Квадратурный демодулятор частоты на центральной частоте 1750 Гц
            val centerFreq = 1750.0
            var phaseAcc = 0.0
            val phaseStep = 2.0 * PI * centerFreq / sampleRate
            var prevI = 0f
            var prevQ = 0f
            var lpI = 0f
            var lpQ = 0f

            val gStart = ((syncPulse + syncPorch) * sampleRate).toInt()
            val gEnd = gStart + (channelTm * sampleRate).toInt()
            val bStart = gEnd + (sepPulse * sampleRate).toInt()
            val bEnd = bStart + (channelTm * sampleRate).toInt()
            val rStart = bEnd + (sepPulse * sampleRate).toInt()
            val rEnd = rStart + (channelTm * sampleRate).toInt()

            recorder.startRecording()

            while (isRunning) {
                val read = recorder.read(readBuf, 0, readBuf.size)
                if (read <= 0) continue

                val freqChunk = FloatArray(read)
                for (i in 0 until read) {
                    val s = readBuf[i] / 32768f
                    val mixI = (s * cos(phaseAcc)).toFloat()
                    val mixQ = (-s * sin(phaseAcc)).toFloat()
                    phaseAcc += phaseStep
                    if (phaseAcc > 2.0 * PI) phaseAcc -= 2.0 * PI

                    // ФНЧ для выделения модуляции
                    lpI += 0.18f * (mixI - lpI)
                    lpQ += 0.18f * (mixQ - lpQ)

                    val cross = prevI * lpQ - prevQ * lpI
                    val dot = prevI * lpI + prevQ * lpQ
                    val dPhase = atan2(cross.toDouble(), dot.toDouble())
                    val instFreq = centerFreq + (dPhase * sampleRate / (2.0 * PI))
                    freqChunk[i] = instFreq.toFloat()

                    prevI = lpI
                    prevQ = lpQ
                }

                val combined = FloatArray(audioRing.size + freqChunk.size)
                System.arraycopy(audioRing, 0, combined, 0, audioRing.size)
                System.arraycopy(freqChunk, 0, combined, audioRing.size, freqChunk.size)
                audioRing = combined

                while (audioRing.size >= samplesPerLine + syncSamples && isRunning) {
                    if (!receiving) {
                        var syncStart = -1
                        val searchLimit = minOf(audioRing.size - syncSamples, syncSamples * 4)
                        for (idx in 0 until searchLimit) {
                            var hits = 0
                            for (k in 0 until syncSamples) {
                                val f = audioRing[idx + k]
                                if (f in 1120f..1280f) hits++
                            }
                            if (hits > syncSamples * 0.72) {
                                syncStart = idx
                                break
                            }
                        }

                        if (syncStart >= 0) {
                            audioRing = audioRing.copyOfRange(syncStart, audioRing.size)
                            receiving = true
                            currentLine = 0
                            runOnUiThread {
                                bitmap.eraseColor(Color.BLACK)
                                imageView.setImageBitmap(bitmap)
                                statusText.text = "Синхронизация поймана! Приём..."
                            }
                        } else {
                            audioRing = audioRing.copyOfRange(syncSamples * 2, audioRing.size)
                        }
                    } else {
                        val rowPixels = IntArray(width)
                        for (x in 0 until width) {
                            val g = sampleChannel(audioRing, gStart, gEnd, x)
                            val b = sampleChannel(audioRing, bStart, bEnd, x)
                            val r = sampleChannel(audioRing, rStart, rEnd, x)
                            rowPixels[x] = Color.rgb(r, g, b)
                        }

                        val lineToDraw = currentLine
                        runOnUiThread {
                            if (lineToDraw < height) {
                                bitmap.setPixels(rowPixels, 0, width, 0, lineToDraw, width, 1)
                                imageView.invalidate()
                                statusText.text = "Принято строк: ${lineToDraw + 1} / $height"
                            }
                        }

                        currentLine++

                        // Подстройка по следующему синхроимпульсу
                        var offset = 0
                        for (shift in -35..35) {
                            val pos = samplesPerLine + shift
                            if (pos >= 0 && pos + 20 < audioRing.size) {
