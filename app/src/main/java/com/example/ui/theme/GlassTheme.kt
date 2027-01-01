package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Troubleshoot
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.R
import com.example.usb.CauseLikelihood
import com.example.usb.FailureDiagnosticsReport

@Composable
fun GlassMeshBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.linearGradient(
                    colors = listOf(
                        GlassBgDeep,
                        GlassBgMid,
                        Color(0xFF0A1629),
                        GlassBgDeep,
                    ),
                ),
            ),
    ) {
        val blurMod = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Modifier.fillMaxSize().blur(88.dp)
        } else {
            Modifier.fillMaxSize()
        }
        Canvas(modifier = blurMod) {
            val w = size.width
            val h = size.height
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassOrbCyan.copy(alpha = 0.30f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.16f, h * 0.14f),
                    radius = w * 0.68f,
                ),
                center = Offset(w * 0.16f, h * 0.14f),
                radius = w * 0.68f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassOrbViolet.copy(alpha = 0.24f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.88f, h * 0.34f),
                    radius = w * 0.64f,
                ),
                center = Offset(w * 0.88f, h * 0.34f),
                radius = w * 0.64f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassOrbEmerald.copy(alpha = 0.20f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.28f, h * 0.86f),
                    radius = w * 0.72f,
                ),
                center = Offset(w * 0.28f, h * 0.86f),
                radius = w * 0.72f,
            )
        }
        content()
    }
}

fun glassCardBorderBrush(
    accentColor: Color = GlassCardBorderBright,
    accentAlpha: Float = 0.42f,
): Brush = Brush.linearGradient(
    colors = listOf(
        Color.White.copy(alpha = (accentAlpha * 0.78f).coerceAtMost(0.65f)),
        accentColor.copy(alpha = accentAlpha),
        GlassCardBorderSoft.copy(alpha = 0.20f),
        accentColor.copy(alpha = accentAlpha * 0.48f),
    ),
    start = Offset.Zero,
    end = Offset(900f, 900f),
)

/**
 * Base/bottom glass layer card: translucent frosted fill + thin specular top highlight
 * + RenderEffect backdrop glow on Android 12+ (with rich translucent fallback on Android < 12).
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    accentBorderColor: Color = GlassCardBorderBright,
    accentBorderAlpha: Float = 0.38f,
    containerColor: Color = GlassCardFill.copy(
        alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.56f else 0.72f,
    ),
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier,
        shape = shape,
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
        ),
        border = BorderStroke(
            width = 1.dp,
            brush = glassCardBorderBrush(accentBorderColor, accentBorderAlpha),
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape),
        ) {
            // Frosted backdrop diffusion layer (kept strictly behind foreground text)
            val frostBackdropModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Modifier
                    .matchParentSize()
                    .blur(18.dp)
            } else {
                Modifier.matchParentSize()
            }
            Box(
                modifier = frostBackdropModifier
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.08f),
                                Color.Transparent,
                                Color(0xFF040A14).copy(alpha = 0.14f),
                            ),
                        ),
                    ),
            )
            // Soft inner specular rim at the top edge
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                Color.Transparent,
                                Color.White.copy(alpha = 0.24f),
                                Color.Transparent,
                            ),
                        ),
                    ),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

/**
 * Elevated top-layer glass card with deeper ambient shadow and brighter frosted sheen,
 * creating distinct two-layer iOS glass depth above bottom-layer cards.
 */
@Composable
fun GlassTopCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(20.dp),
    accentBorderColor: Color = GlassCardBorderBright,
    accentBorderAlpha: Float = 0.56f,
    containerColor: Color = GlassCardElevatedFill.copy(
        alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.68f else 0.82f,
    ),
    content: @Composable ColumnScope.() -> Unit,
) {
    val elevatedModifier = modifier.shadow(
        elevation = 14.dp,
        shape = shape,
        ambientColor = Color.Black.copy(alpha = 0.45f),
        spotColor = accentBorderColor.copy(alpha = 0.26f),
    )
    Card(
        modifier = elevatedModifier,
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(
            width = 1.2.dp,
            brush = glassCardBorderBrush(accentBorderColor, accentBorderAlpha),
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape),
        ) {
            val frostBackdropModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Modifier
                    .matchParentSize()
                    .blur(22.dp)
            } else {
                Modifier.matchParentSize()
            }
            Box(
                modifier = frostBackdropModifier
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.13f),
                                accentBorderColor.copy(alpha = 0.05f),
                                Color.Transparent,
                                Color(0xFF040914).copy(alpha = 0.16f),
                            ),
                        ),
                    ),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(1.dp)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.08f),
                                Color.White.copy(alpha = 0.36f),
                                Color.White.copy(alpha = 0.08f),
                            ),
                        ),
                    ),
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                content = content,
            )
        }
    }
}

@Composable
fun GlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(12.dp),
    containerColor: Color = GlassCardElevatedFill.copy(alpha = 0.56f),
    borderColor: Color = GlassCardBorderBright.copy(alpha = 0.24f),
    borderWidth: Dp = 1.dp,
    content: @Composable () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = shape,
        color = containerColor,
        border = BorderStroke(borderWidth, borderColor),
        content = content,
    )
}

/**
 * Shared frosted iOS-like glass dialog container used across all app dialogs.
 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    accentBorderColor: Color = GlassCardBorderBright,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false),
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = properties,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            GlassTopCard(
                modifier = modifier
                    .widthIn(max = 520.dp)
                    .heightIn(max = 680.dp)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                accentBorderColor = accentBorderColor,
                accentBorderAlpha = 0.55f,
                containerColor = GlassCardElevatedFill.copy(
                    alpha = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) 0.84f else 0.94f,
                ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
fun FailureDiagnosticsCard(
    report: FailureDiagnosticsReport,
    onCopySummary: () -> Unit,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    GlassTopCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("failure_diagnostics_card"),
        accentBorderColor = MaterialTheme.colorScheme.error,
        accentBorderAlpha = 0.72f,
        containerColor = Color(0xFF28121B).copy(alpha = 0.78f),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Troubleshoot,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                    Column {
                        Text(
                            text = stringResource(R.string.title_failure_diagnostics),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = report.failingItem,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                if (onDismiss != null) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("dismiss_failure_diagnostics_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Dismiss diagnostics",
                            tint = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            GlassSurface(
                shape = RoundedCornerShape(10.dp),
                containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f),
                borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.35f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = report.errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    if (report.registerCounterSummary.isNotBlank()) {
                        Text(
                            text = report.registerCounterSummary,
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f),
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                report.rankedCauses.forEachIndexed { index, cause ->
                    val badgeBg = when (cause.likelihood) {
                        CauseLikelihood.HIGH -> MaterialTheme.colorScheme.error
                        CauseLikelihood.MEDIUM -> MaterialTheme.colorScheme.secondary
                        CauseLikelihood.LOW -> MaterialTheme.colorScheme.surfaceVariant
                    }
                    val badgeFg = when (cause.likelihood) {
                        CauseLikelihood.HIGH -> MaterialTheme.colorScheme.onError
                        CauseLikelihood.MEDIUM -> MaterialTheme.colorScheme.onSecondary
                        CauseLikelihood.LOW -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    GlassSurface(
                        shape = RoundedCornerShape(10.dp),
                        containerColor = GlassCardFill.copy(alpha = 0.55f),
                        borderColor = badgeBg.copy(alpha = 0.42f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("diagnostic_cause_${cause.id}"),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = badgeBg,
                                ) {
                                    Text(
                                        text = "#${index + 1} ${cause.likelihood.label}",
                                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                        fontWeight = FontWeight.Bold,
                                        color = badgeFg,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = cause.title,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            Text(
                                text = "Fix: ${cause.suggestedFix}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (cause.evidence.isNotEmpty()) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                                Text(
                                    text = "Evidence: ${cause.evidence.joinToString(" | ")}",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.9f),
                                )
                            }
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = onCopySummary,
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag("copy_diagnostic_summary_button"),
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
                Text(text = stringResource(R.string.action_copy_summary))
            }
        }
    }
}
