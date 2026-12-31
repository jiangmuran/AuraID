package com.auraid.app.ui.camera

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.auraid.app.data.MatchResult
import com.auraid.app.data.SchemaDef
import com.auraid.app.engine.TrackedFace
import com.auraid.app.ui.theme.AppleColors
import com.auraid.app.ui.theme.AppleShapes
import com.auraid.app.ui.theme.TabularNumStyle
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Apple Camera-inspired viewfinder overlay:
 *  - Fluid spring-interpolated corner focus brackets (Gold while focusing, Mint when verified)
 *  - Crisp squircle frosted glass nameplate above recognized faces (zero capsules)
 *  - Exact center-crop coordinate projection matching PreviewView.ScaleType.FILL_CENTER
 */
@Composable
fun FaceReticleOverlay(
    faces: List<TrackedFace>,
    frameWidth: Int,
    frameHeight: Int,
    schema: SchemaDef,
    selectedEntityId: String?,
    showDiagnostics: Boolean,
    onSelectMatch: (MatchResult) -> Unit,
    modifier: Modifier = Modifier
) {
    val density = LocalDensity.current

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val viewW = with(density) { maxWidth.toPx() }
        val viewH = with(density) { maxHeight.toPx() }

        // Compute exact FILL_CENTER crop transform from frame (frameWidth x frameHeight) to viewport
        val safeFW = frameWidth.coerceAtLeast(1).toFloat()
        val safeFH = frameHeight.coerceAtLeast(1).toFloat()
        val scale = max(viewW / safeFW, viewH / safeFH)
        val scaledW = safeFW * scale
        val scaledH = safeFH * scale
        val offsetX = (viewW - scaledW) * 0.5f
        val offsetY = (viewH - scaledH) * 0.5f

        faces.forEach { face ->
            val stableKey = if (face.isLingering) {
                "linger:${face.match?.entity?.entityId ?: face.trackId}"
            } else {
                "live:${face.trackId}"
            }
            key(stableKey) {
                val targetL = offsetX + face.rect.left * scaledW
                val targetT = offsetY + face.rect.top * scaledH
                val targetR = offsetX + face.rect.right * scaledW
                val targetB = offsetY + face.rect.bottom * scaledH

                val smoothSpec = spring<Float>(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = 750f
                )
                val left by animateFloatAsState(targetL, smoothSpec, label = "l")
                val top by animateFloatAsState(targetT, smoothSpec, label = "t")
                val right by animateFloatAsState(targetR, smoothSpec, label = "r")
                val bottom by animateFloatAsState(targetB, smoothSpec, label = "b")

                val boxW = (right - left).coerceAtLeast(28f)
                val boxH = (bottom - top).coerceAtLeast(28f)
                val isCrowded = faces.size >= 3
                val match = face.match
                val isSelected = match != null && match.entity.entityId == selectedEntityId
                val resolved = remember(match, schema) { match?.let { schema.resolveFor(it.entity) } }
                val typeAccent = remember(resolved, match) {
                    parseAccentColor(resolved?.accentColorHex, match?.entity?.entityType)
                }

                val bracketColor by animateColorAsState(
                    targetValue = when {
                        match != null && isSelected -> typeAccent
                        match != null && face.isLingering -> Color.White.copy(alpha = 0.78f)
                        match != null -> Color.White.copy(alpha = 0.92f)
                        else -> AppleColors.CameraGold
                    },
                    animationSpec = tween(260, easing = FastOutSlowInEasing),
                    label = "bracketColor"
                )

                val animatedLingerAlpha by animateFloatAsState(
                    targetValue = if (face.isLingering) face.lingerAlpha else 1f,
                    animationSpec = tween(220, easing = FastOutSlowInEasing),
                    label = "lingerAlpha"
                )

                val pulseAlpha = if (match == null && face.isAnalyzing) {
                    val pulseTransition = rememberInfiniteTransition(label = "pulse")
                    val anim by pulseTransition.animateFloat(
                        initialValue = 0.58f,
                        targetValue = 1.0f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(900, easing = FastOutSlowInEasing),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "pulseAlpha"
                    )
                    anim
                } else {
                    0.98f
                }
                val effectiveAlpha = pulseAlpha * animatedLingerAlpha

                // Precision Apple Camera L-corner reticle
                Canvas(
                    modifier = Modifier
                        .fillMaxSize()
                ) {
                    val strokePx = if (isSelected) 2.4.dp.toPx() else if (isCrowded) 1.6.dp.toPx() else 2.0.dp.toPx()
                    val cornerRadius = (minOf(boxW, boxH) * 0.14f).coerceIn(5.dp.toPx(), 16.dp.toPx())
                    val armLen = (minOf(boxW, boxH) * 0.24f).coerceIn(9.dp.toPx(), 30.dp.toPx())
                    val c = bracketColor.copy(alpha = effectiveAlpha)

                    // Subtle soft glow behind corners
                    val glowStroke = Stroke(
                        width = strokePx * 2.4f,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round
                    )
                    val crispStroke = Stroke(
                        width = strokePx,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                        pathEffect = if (face.isLingering) {
                            PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f)
                        } else null
                    )

                    val path = Path().apply {
                        // Top-left
                        moveTo(left, top + armLen)
                        lineTo(left, top + cornerRadius)
                        quadraticTo(left, top, left + cornerRadius, top)
                        lineTo(left + armLen, top)

                        // Top-right
                        moveTo(right - armLen, top)
                        lineTo(right - cornerRadius, top)
                        quadraticTo(right, top, right, top + cornerRadius)
                        lineTo(right, top + armLen)

                        // Bottom-right
                        moveTo(right, bottom - armLen)
                        lineTo(right, bottom - cornerRadius)
                        quadraticTo(right, bottom, right - cornerRadius, bottom)
                        lineTo(right - armLen, bottom)

                        // Bottom-left
                        moveTo(left + armLen, bottom)
                        lineTo(left + cornerRadius, bottom)
                        quadraticTo(left, bottom, left, bottom - cornerRadius)
                        lineTo(left, bottom - armLen)
                    }

                    drawPath(path, color = Color.Black.copy(alpha = 0.28f * animatedLingerAlpha), style = glowStroke)
                    drawPath(path, color = c, style = crispStroke)

                    // Subtle center alignment ticks on Apple Camera viewfinder style when matched
                    if (match != null) {
                        val tickLen = 5.dp.toPx()
                        val midX = (left + right) * 0.5f
                        drawLine(
                            color = c.copy(alpha = 0.55f),
                            start = Offset(midX - tickLen, top),
                            end = Offset(midX + tickLen, top),
                            strokeWidth = 1.4.dp.toPx(),
                            cap = StrokeCap.Round
                        )
                    }
                }

                // Tappable hit area over the face + floating nameplate (compact in crowded multi-face scenes)
                val maxLabelWidthPx = with(density) { (if (isCrowded) 148.dp else 210.dp).toPx() }
                val tagOffsetX = left.coerceIn(10f, (viewW - maxLabelWidthPx).coerceAtLeast(10f))
                val tagOffsetY = (top - with(density) { (if (isCrowded) 44.dp else 56.dp).toPx() })
                    .coerceAtLeast(with(density) { 92.dp.toPx() })

                if (match != null) {
                    val boxWDp = with(density) { boxW.toDp() }
                    val boxHDp = with(density) { boxH.toDp() }
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
                            .size(boxWDp, boxHDp)
                            .clickable(
                                indication = null,
                                interactionSource = remember { MutableInteractionSource() }
                            ) { onSelectMatch(match) }
                    )

                    // 100% schema-driven metadata line (zero industry hardcoding!)
                    val tagValues = remember(match, resolved) {
                        val pre = match.entity.normalizedTags
                        if (pre.isNotEmpty()) pre
                        else (resolved?.tagKeys ?: emptyList()).mapNotNull { match.entity.fieldValue(it) }
                    }
                    val metaLine = (listOfNotNull(resolved?.typeLabel) + tagValues)
                        .distinct()
                        .take(3)
                        .joinToString(" · ")
                        .ifBlank { match.entity.subtitle ?: "" }

                    Column(
                        modifier = Modifier
                            .offset { IntOffset(tagOffsetX.roundToInt(), tagOffsetY.roundToInt()) }
                            .alpha(animatedLingerAlpha)
                            .widthIn(min = if (isCrowded) 88.dp else 120.dp, max = if (isCrowded) 152.dp else 220.dp)
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SurfaceGlass)
                            .border(
                                width = 0.6.dp,
                                color = if (isSelected) typeAccent.copy(alpha = 0.65f)
                                else AppleColors.HairlineBorder,
                                shape = AppleShapes.Control
                            )
                            .clickable { onSelectMatch(match) }
                            .padding(
                                horizontal = if (isCrowded) 8.dp else 11.dp,
                                vertical = if (isCrowded) 5.dp else 7.dp
                            )
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = match.entity.displayName,
                                color = AppleColors.LabelPrimary,
                                fontSize = if (isCrowded) 12.sp else 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Spacer(modifier = Modifier.width(if (isCrowded) 5.dp else 8.dp))
                            Text(
                                text = if (showDiagnostics) {
                                    String.format(Locale.US, "%.2f", match.cosine)
                                } else {
                                    "${match.confidencePct.roundToInt()}%"
                                },
                                color = typeAccent,
                                fontSize = if (isCrowded) 11.sp else 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                style = TabularNumStyle
                            )
                        }
                        if (metaLine.isNotBlank() && !isCrowded) {
                            Text(
                                text = metaLine,
                                color = AppleColors.LabelSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                } else if (face.hasChecked) {
                    val label = if (showDiagnostics && face.bestRawCosine != null) {
                        String.format(Locale.US, "未匹配 · cos %.2f", face.bestRawCosine)
                    } else {
                        "未匹配"
                    }
                    Box(
                        modifier = Modifier
                            .offset { IntOffset(tagOffsetX.roundToInt(), (top - with(density) { 36.dp.toPx() }).coerceAtLeast(with(density) { 96.dp.toPx() }).roundToInt()) }
                            .clip(AppleShapes.Control)
                            .background(AppleColors.SurfaceGlassLight)
                            .border(0.5.dp, AppleColors.HairlineBorder, AppleShapes.Control)
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = label,
                            color = AppleColors.LabelSecondary,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            style = TabularNumStyle
                        )
                    }
                }
            }
        }
    }
}
