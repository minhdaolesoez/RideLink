package com.ridelink.intercom.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ridelink.intercom.ui.formatDb
import com.ridelink.intercom.ui.meterFraction
import com.ridelink.intercom.ui.theme.RideLinkPalette

@Composable
fun PanelCard(
    modifier: Modifier = Modifier,
    accent: Color? = null,
    contentPadding: androidx.compose.foundation.layout.PaddingValues = androidx.compose.foundation.layout.PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(RideLinkPalette.Panel)
            .border(
                width = if (accent != null) 1.5.dp else 1.dp,
                color = accent?.copy(alpha = 0.6f) ?: RideLinkPalette.Stroke,
                shape = shape,
            )
            .padding(contentPadding),
        content = content,
    )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween,
    ) {
        Text(
            text = text.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = RideLinkPalette.TextMuted,
        )
        trailing?.invoke()
    }
}

@Composable
fun StatusChip(
    text: String,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    color: Color = RideLinkPalette.Ok,
    icon: ImageVector? = null,
) {
    val shape = RoundedCornerShape(50)
    val background = if (active) color.copy(alpha = 0.16f) else RideLinkPalette.PanelHigh
    val foreground = if (active) color else RideLinkPalette.TextSecondary
    Row(
        modifier = modifier
            .clip(shape)
            .background(background)
            .border(1.dp, if (active) color.copy(alpha = 0.45f) else RideLinkPalette.Stroke, shape)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = foreground, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = text.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = foreground,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ModePill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    accent: Color = RideLinkPalette.Accent,
) {
    val shape = RoundedCornerShape(14.dp)
    val background = when {
        selected -> accent.copy(alpha = 0.18f)
        else -> RideLinkPalette.PanelHigh
    }
    val border = when {
        selected -> accent.copy(alpha = 0.8f)
        else -> RideLinkPalette.Stroke
    }
    val textColor = when {
        !enabled -> RideLinkPalette.TextMuted.copy(alpha = 0.5f)
        selected -> accent
        else -> RideLinkPalette.TextSecondary
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(background)
            .border(if (selected) 1.5.dp else 1.dp, border, shape)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics {
                role = Role.Button
                this.selected = selected
            }
            .padding(horizontal = 10.dp, vertical = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = textColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun LiveDot(color: Color, modifier: Modifier = Modifier, size: Int = 8) {
    Box(
        modifier = modifier
            .size(size.dp)
            .clip(CircleShape)
            .background(color),
    )
}

/**
 * Horizontal dBFS meter. [db] is in dBFS (-120..0); the bar spans -60..0.
 */
@Composable
fun LevelMeter(
    label: String,
    db: Float,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    activeColor: Color = RideLinkPalette.Accent,
) {
    val fraction = meterFraction(db)
    val barColor = when {
        db > -3f -> RideLinkPalette.Danger
        db > -12f -> activeColor
        else -> RideLinkPalette.Ok
    }
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null, tint = RideLinkPalette.TextSecondary, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                text = label.uppercase(),
                style = MaterialTheme.typography.labelSmall,
                color = RideLinkPalette.TextSecondary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatDb(db),
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = if (db > -60f) RideLinkPalette.TextPrimary else RideLinkPalette.TextMuted,
            )
        }
        Spacer(Modifier.height(6.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(RideLinkPalette.PanelHigh),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(fraction)
                    .height(10.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                RideLinkPalette.Ok.copy(alpha = 0.75f),
                                barColor,
                            ),
                        ),
                    ),
            )
        }
        Spacer(Modifier.height(3.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.SpaceBetween) {
            Text("-60", style = MaterialTheme.typography.labelSmall, color = RideLinkPalette.TextMuted)
            Text("0 dBFS", style = MaterialTheme.typography.labelSmall, color = RideLinkPalette.TextMuted)
        }
    }
}

@Composable
fun meterSliderColors() = SliderDefaults.colors(
    thumbColor = RideLinkPalette.Accent,
    activeTrackColor = RideLinkPalette.Accent,
    inactiveTrackColor = RideLinkPalette.Stroke,
    activeTickColor = Color.Transparent,
    inactiveTickColor = Color.Transparent,
)
