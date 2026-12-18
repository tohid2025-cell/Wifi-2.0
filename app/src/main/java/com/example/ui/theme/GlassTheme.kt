package com.example.ui.theme

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
                Brush.verticalGradient(
                    colors = listOf(
                        GlassBgDeep,
                        GlassBgMid,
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
                        GlassOrbCyan.copy(alpha = 0.28f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.16f, h * 0.14f),
                    radius = w * 0.65f,
                ),
                center = Offset(w * 0.16f, h * 0.14f),
                radius = w * 0.65f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassOrbViolet.copy(alpha = 0.22f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.88f, h * 0.34f),
                    radius = w * 0.62f,
                ),
                center = Offset(w * 0.88f, h * 0.34f),
                radius = w * 0.62f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        GlassOrbEmerald.copy(alpha = 0.18f),
                        Color.Transparent,
                    ),
                    center = Offset(w * 0.28f, h * 0.86f),
                    radius = w * 0.70f,
                ),
                center = Offset(w * 0.28f, h * 0.86f),
                radius = w * 0.70f,
            )
        }
        content()
    }
}

fun glassCardBorderBrush(
    accentColor: Color = GlassCardBorderBright,
    accentAlpha: Float = 0.36f,
): Brush = Brush.linearGradient(
    colors = listOf(
        accentColor.copy(alpha = accentAlpha),
        GlassCardBorderSoft.copy(alpha = 0.22f),
        accentColor.copy(alpha = accentAlpha * 0.55f),
    ),
)

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(18.dp),
    accentBorderColor: Color = GlassCardBorderBright,
    accentBorderAlpha: Float = 0.36f,
    containerColor: Color = GlassCardFill.copy(alpha = 0.66f),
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
                .background(
                    Brush.linearGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.06f),
                            Color.Transparent,
                            Color.White.copy(alpha = 0.02f),
                        ),
                    ),
                ),
        ) {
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
    containerColor: Color = GlassCardElevatedFill.copy(alpha = 0.54f),
    borderColor: Color = GlassCardBorderBright.copy(alpha = 0.22f),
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

@Composable
fun FailureDiagnosticsCard(
    report: FailureDiagnosticsReport,
    onCopySummary: () -> Unit,
    onDismiss: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    GlassCard(
        modifier = modifier
            .fillMaxWidth()
            .testTag("failure_diagnostics_card"),
        accentBorderColor = MaterialTheme.colorScheme.error,
        accentBorderAlpha = 0.72f,
        containerColor = Color(0xFF28121B).copy(alpha = 0.76f),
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
