package com.music.bitchord.ui.tv.auth

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp

@Composable
fun TvQrCodeView(
    content: String,
    modifier: Modifier = Modifier,
    size: Dp = 152.dp,
    quietZone: Int = 3,
) {
    // Pre-rasterize into a tiny 1px-per-module ImageBitmap once per content change
    // instead of issuing ~1,000 drawRect calls on every frame.
    val qrBitmap: ImageBitmap? = remember(content, quietZone) {
        runCatching {
            val matrix = QrCodeGenerator.encode(content)
            if (matrix.isEmpty()) return@runCatching null
            val total = matrix.size + quietZone * 2
            val pixels = IntArray(total * total) { 0xFFFFFFFF.toInt() }
            val dark = 0xFF08080B.toInt()
            for (r in matrix.indices) {
                val rowOffset = (r + quietZone) * total + quietZone
                val row = matrix[r]
                for (c in row.indices) {
                    if (row[c]) pixels[rowOffset + c] = dark
                }
            }
            android.graphics.Bitmap.createBitmap(pixels, total, total, android.graphics.Bitmap.Config.ARGB_8888)
                .asImageBitmap()
        }.getOrNull()
    }

    Box(
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(13.dp))
            .background(Color.White)
            .padding(10.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (qrBitmap != null) {
            Canvas(modifier = Modifier.size(size - 19.dp)) {
                drawImage(
                    image = qrBitmap,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(qrBitmap.width, qrBitmap.height),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(this.size.width.toInt(), this.size.height.toInt()),
                    filterQuality = FilterQuality.None,
                )
            }
        }
    }
}
