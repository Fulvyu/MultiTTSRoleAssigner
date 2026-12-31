package com.multitts.assigner.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.multitts.assigner.engine.BookCoverStore
import com.multitts.assigner.ui.theme.LocalBentoPalette
import kotlin.math.abs

private data class SpinePalette(
    val top: Color,
    val bottom: Color,
    val spine: Color
)

private val DEFAULT_SPINE_PALETTES = listOf(
    SpinePalette(Color(0xFF2B4C7E), Color(0xFF1A2F52), Color(0xFF14243F)),
    SpinePalette(Color(0xFF6B3E4B), Color(0xFF472530), Color(0xFF361A23)),
    SpinePalette(Color(0xFF2D5D56), Color(0xFF1B3C37), Color(0xFF132D29)),
    SpinePalette(Color(0xFF5B4B7A), Color(0xFF3B2E54), Color(0xFF2C2140)),
    SpinePalette(Color(0xFF7A5638), Color(0xFF4F3621), Color(0xFF3D2918)),
    SpinePalette(Color(0xFF395B64), Color(0xFF243B42), Color(0xFF1A2C32)),
    SpinePalette(Color(0xFF4B5D42), Color(0xFF2F3D29), Color(0xFF232E1E)),
    SpinePalette(Color(0xFF495464), Color(0xFF2E3642), Color(0xFF212832))
)

/**
 * 书籍竖版封面组件：
 * - 优先异步加载本地自定义/EPUB 内嵌封面或阅读远程封面；
 * - 无封面时绘制带书脊装订线与标题排版的经典文字封面；
 * - 支持在封面右上角按需叠加「🎧 听书中」状态角标。
 */
@Composable
fun BookCoverImage(
    title: String,
    author: String = "",
    localCoverPath: String = "",
    coverUrl: String = "",
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 10.dp,
    compactText: Boolean = false,
    showListeningBadge: Boolean = false
) {
    val context = LocalContext.current.applicationContext
    val palette = LocalBentoPalette.current
    val shape = RoundedCornerShape(cornerRadius)

    val loadedBitmap by produceState<Bitmap?>(
        initialValue = null,
        key1 = localCoverPath,
        key2 = coverUrl
    ) {
        value = if (localCoverPath.isNotBlank() || coverUrl.isNotBlank()) {
            BookCoverStore.loadCoverBitmap(context, localCoverPath, coverUrl)
        } else {
            null
        }
    }

    val spineColors = remember(title) {
        val idx = abs(title.hashCode()) % DEFAULT_SPINE_PALETTES.size
        DEFAULT_SPINE_PALETTES[idx]
    }

    Surface(
        modifier = modifier,
        shape = shape,
        color = spineColors.bottom,
        border = BorderStroke(0.5.dp, palette.border.copy(alpha = 0.65f)),
        shadowElevation = if (palette.isDark) 0.dp else 1.5.dp
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            val bmp = loadedBitmap
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // 书脊样式默认文字封面
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(spineColors.top, spineColors.bottom)
                            )
                        )
                ) {
                    // 左侧书脊阴影与细装订线
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(if (compactText) 6.dp else 10.dp)
                            .background(spineColors.spine.copy(alpha = 0.72f))
                    )
                    Box(
                        modifier = Modifier
                            .padding(start = if (compactText) 6.dp else 10.dp)
                            .fillMaxHeight()
                            .width(1.dp)
                            .background(Color.White.copy(alpha = 0.16f))
                    )

                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(
                                start = if (compactText) 10.dp else 16.dp,
                                end = if (compactText) 6.dp else 10.dp,
                                top = if (compactText) 8.dp else 14.dp,
                                bottom = if (compactText) 6.dp else 12.dp
                            ),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = title.ifBlank { "未命名" },
                            color = Color.White.copy(alpha = 0.94f),
                            fontSize = if (compactText) 10.sp else 13.sp,
                            lineHeight = if (compactText) 13.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = if (compactText) 3 else 4,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (author.isNotBlank() && !compactText) {
                            Text(
                                text = author,
                                color = Color.White.copy(alpha = 0.72f),
                                fontSize = 10.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            if (showListeningBadge) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp),
                    shape = RoundedCornerShape(6.dp),
                    color = Color.White.copy(alpha = 0.94f),
                    shadowElevation = 2.dp
                ) {
                    Text(
                        text = "🎧 听书中",
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF1F2937),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

/**
 * 3×3 宫格视图单本书籍卡片：竖版圆角封面 + 居中书名；仅当前正在听的书展示「🎧 听书中」角标。
 */
@Composable
fun GridBookTile(
    title: String,
    author: String = "",
    localCoverPath: String = "",
    coverUrl: String = "",
    isActiveListening: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalBentoPalette.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BookCoverImage(
            title = title,
            author = author,
            localCoverPath = localCoverPath,
            coverUrl = coverUrl,
            cornerRadius = 10.dp,
            showListeningBadge = isActiveListening,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = palette.textPrimary,
            maxLines = 2,
            minLines = 2,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp)
        )
    }
}
