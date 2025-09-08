package com.example.delaycamera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.renderscript.*
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

class YuvToRgbConverter(context: Context) {
    private val rs = RenderScript.create(context)
    private val scriptYuvToRgb = ScriptIntrinsicYuvToRGB.create(rs, Element.U8_4(rs))

    private var inputAllocation: Allocation? = null
    private var outputAllocation: Allocation? = null
    private var yuvType: Type? = null
    private var rgbaType: Type? = null

    private var lastWidth = 0
    private var lastHeight = 0
    private var nv21Buffer: ByteArray = ByteArray(0)

    @Synchronized
    fun yuvToRgb(image: ImageProxy, outputBitmap: Bitmap) {
        require(image.format == ImageFormat.YUV_420_888) {
            "Only YUV_420_888 is supported."
        }

        val width = image.width
        val height = image.height

        // 必要に応じてRS Allocationを作り直す
        if (width != lastWidth || height != lastHeight || inputAllocation == null || outputAllocation == null) {
            val nv21Size = width * height + 2 * (width * height / 4)
            nv21Buffer = ByteArray(nv21Size)

            yuvType = Type.Builder(rs, Element.U8(rs)).setX(nv21Size).create()
            inputAllocation = Allocation.createTyped(rs, yuvType, Allocation.USAGE_SCRIPT)

            rgbaType = Type.Builder(rs, Element.RGBA_8888(rs))
                .setX(width)
                .setY(height)
                .create()
            outputAllocation = Allocation.createTyped(rs, rgbaType, Allocation.USAGE_SCRIPT)

            lastWidth = width
            lastHeight = height
        }

        // ==== ここがポイント：YUV_420_888 → NV21(VU) に詰め替える ====
        yuv420ToNv21(image, nv21Buffer)

        // RS で変換
        inputAllocation!!.copyFrom(nv21Buffer)
        scriptYuvToRgb.setInput(inputAllocation)
        scriptYuvToRgb.forEach(outputAllocation)
        outputAllocation!!.copyTo(outputBitmap)
    }

    private fun yuv420ToNv21(image: ImageProxy, out: ByteArray) {
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val ySize = image.width * image.height
        val uvSize = ySize / 2 // NV21 のUV合計サイズ

        // Yをコピー（行ストライド考慮）
        copyPlane(yPlane.buffer, yPlane.rowStride, 1, image.width, image.height, out, 0)

        // UV を VU の順に交互で詰める（NV21）
        // 各プレーンの pixelStride/rowStride を考慮してサンプリングする
        val chromaHeight = image.height / 2
        val chromaWidth = image.width / 2

        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer
        val uRowStride = uPlane.rowStride
        val vRowStride = vPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vPixelStride = vPlane.pixelStride

        var outIndex = ySize
        for (row in 0 until chromaHeight) {
            val uRowStart = row * uRowStride
            val vRowStart = row * vRowStride
            for (col in 0 until chromaWidth) {
                val uIndex = uRowStart + col * uPixelStride
                val vIndex = vRowStart + col * vPixelStride
                // NV21 は V, U の順番
                out[outIndex++] = vBuf.get(vIndex)
                out[outIndex++] = uBuf.get(uIndex)
            }
        }
    }

    private fun copyPlane(
        src: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
        out: ByteArray,
        outOffset: Int
    ) {
        var outputPos = outOffset
        val rowBuffer = ByteArray(rowStride)

        val numRows = height
        val numCols = width

        for (row in 0 until numRows) {
            src.position(row * rowStride)
            if (pixelStride == 1) {
                // 連続しているなら一括コピー
                src.get(out, outputPos, numCols)
                outputPos += numCols
            } else {
                // 1pxごとに読み出し
                src.get(rowBuffer, 0, rowStride)
                var col = 0
                while (col < numCols) {
                    out[outputPos++] = rowBuffer[col * pixelStride]
                    col++
                }
            }
        }
    }
}
