package com.example.ui.theme

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt

// ==========================================
// ZYNE OFFERS — SHARED PREMIUM COMPONENTS
// A small, deliberately restrained set of building blocks so every screen
// (user-facing and admin) reads as one product instead of a pile of
// one-off screens. Real ₹ amounts only — no coins, no cartoon iconography.
// ==========================================

private val inrFormat: NumberFormat = NumberFormat.getNumberInstance(Locale("en", "IN")).apply {
    maximumFractionDigits = 2
    minimumFractionDigits = 0
}

fun formatInr(amount: Double): String = "₹${inrFormat.format(amount)}"

/**
 * Smoothly counts up/down to [target] whenever it changes — the one subtle
 * "futuristic" balance micro-interaction the design brief calls for. No
 * bouncing, no color flash: just a quiet, confident count.
 */
@Composable
fun AnimatedRupeeText(
    target: Double,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.displayLarge,
    color: Color = MaterialTheme.colorScheme.onBackground
) {
    val animatable = remember { Animatable(0f) }
    LaunchedEffect(target) {
        animatable.animateTo(
            targetValue = target.toFloat(),
            animationSpec = tween(durationMillis = 700, easing = LinearEasing)
        )
    }
    Text(
        text = formatInr(animatable.value.toDouble()),
        style = style,
        fontWeight = FontWeight.Bold,
        color = color,
        modifier = modifier
    )
}

/** Semantic transaction-amount text: credits green with "+", debits red with "−". Never coins. */
@Composable
fun SignedAmountText(
    amount: Double,
    isCredit: Boolean,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium
) {
    Text(
        text = (if (isCredit) "+" else "−") + formatInr(kotlin.math.abs(amount)),
        style = style,
        fontWeight = FontWeight.SemiBold,
        color = if (isCredit) ZyneGreen else ZyneRed,
        modifier = modifier
    )
}

/** Small pill status badge — Pending / Approved / Paid / Rejected / Qualified etc. */
@Composable
fun StatusBadge(text: String, tone: BadgeTone, modifier: Modifier = Modifier) {
    val (fg, bg) = when (tone) {
        BadgeTone.Success -> ZyneGreen to ZyneGreenBg
        BadgeTone.Warning -> ZyneAmber to ZyneAmberBg
        BadgeTone.Error -> ZyneRed to ZyneRedBg
        BadgeTone.Info -> ZyneBlue to ZyneBlueLight
        BadgeTone.Neutral -> ZyneTextMuted to ZyneSurface
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 4.dp)
    ) {
        Text(text = text, style = MaterialTheme.typography.labelSmall, color = fg, fontWeight = FontWeight.SemiBold)
    }
}

enum class BadgeTone { Success, Warning, Error, Info, Neutral }

/** Standard premium surface card: soft shadow, minimal border, generous radius — used across every screen. */
@Composable
fun ZyneSoftCard(
    modifier: Modifier = Modifier,
    containerColor: Color = ZyneCard,
    content: @Composable () -> Unit
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, ZyneBorderSubtle)
    ) { content() }
}

/** Hero-only gradient card — reserved for the wallet balance / one key highlight per screen, never everywhere. */
@Composable
fun ZyneHeroCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(ZyneWalletGradient)
    ) { content() }
}

/** Subtle shimmer block for skeleton loading states — quiet, not flashy. */
@Composable
fun ShimmerBlock(modifier: Modifier = Modifier, cornerRadius: Int = 8) {
    val transition = rememberInfiniteTransition(label = "shimmer")
    val alpha by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "shimmerAlpha"
    )
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadius.dp))
            .background(ZyneShimmer.copy(alpha = alpha))
    )
}

/** Compact stat block (label above/below a number) used in Referral/Admin stat rows. */
@Composable
fun StatBlock(label: String, value: String, modifier: Modifier = Modifier, valueColor: Color = ZyneTextPrimary) {
    androidx.compose.foundation.layout.Column(modifier = modifier) {
        Text(text = value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = valueColor)
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = ZyneTextMuted)
    }
}

/**
 * Subtle, app-wide futuristic background: a very faint radial blue glow near
 * the top over a clean near-white base. Deliberately restrained — must never
 * compete with foreground content. Wrap each screen's outermost container
 * with this instead of a flat background color/Modifier.background(ZyneBackground).
 */
@Composable
fun ZyneAppBackground(
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .then(Modifier)
            .background(ZyneBackground)
            .background(
                Brush.radialGradient(
                    colors = listOf(ZyneGlow, Color.Transparent),
                    center = androidx.compose.ui.geometry.Offset.Zero.copy(x = 0.5f, y = 0f),
                    radius = 1600f
                )
            ),
        content = content
    )
}

/**
 * Staggered card/list-item entrance: fade + slide up, delayed by [index] * 40ms
 * (capped) so lists cascade in instead of popping in all at once. Wrap each
 * LazyColumn/LazyVerticalGrid item's content with this.
 */
@Composable
fun StaggeredEntrance(
    index: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    var visible by remember(index) { mutableStateOf(false) }
    LaunchedEffect(index) {
        delay((index.coerceAtMost(10) * 40).toLong())
        visible = true
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = visible,
        enter = androidx.compose.animation.fadeIn(animationSpec = tween(260)) +
            androidx.compose.animation.slideInVertically(
                animationSpec = tween(260),
                initialOffsetY = { it / 6 }
            ),
        modifier = modifier
    ) {
        content()
    }
}

/** Elegant success check — a small circle that scales/fades in with a checkmark. Used for confirmations. */
@Composable
fun SuccessCheckBadge(modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 56.dp) {
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    val scale by androidx.compose.animation.core.animateFloatAsState(
        targetValue = if (shown) 1f else 0.6f,
        animationSpec = androidx.compose.animation.core.spring(
            dampingRatio = androidx.compose.animation.core.Spring.DampingRatioMediumBouncy,
            stiffness = androidx.compose.animation.core.Spring.StiffnessLow
        ),
        label = "successScale"
    )
    Box(
        modifier = modifier
            .size(size)
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(ZyneGreenBg)
            .graphicsLayer(scaleX = scale, scaleY = scale),
        contentAlignment = androidx.compose.ui.Alignment.Center
    ) {
        androidx.compose.material3.Icon(
            imageVector = androidx.compose.material.icons.Icons.Default.Check,
            contentDescription = "Success",
            tint = ZyneGreen,
            modifier = Modifier.size(size * 0.5f)
        )
    }
}

/** Horizontal shake offset for inline validation errors — subtle, quick, professional. Apply as offsetX = rememberShake(trigger).toPx(). */
@Composable
fun rememberShake(trigger: Any?): androidx.compose.ui.unit.Dp {
    val offset = remember { Animatable(0f) }
    LaunchedEffect(trigger) {
        if (trigger == null) return@LaunchedEffect
        val seq = listOf(0f, -8f, 8f, -6f, 6f, -3f, 3f, 0f)
        for (v in seq) {
            offset.animateTo(v, animationSpec = tween(40))
        }
    }
    return offset.value.dp
}

/** Reusable "nothing here yet" state — soft icon + message, never a blank screen. */
@Composable
fun ZyneEmptyState(
    title: String,
    message: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier
) {
    androidx.compose.foundation.layout.Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(ZyneSurface),
            contentAlignment = androidx.compose.ui.Alignment.Center
        ) {
            androidx.compose.material3.Icon(icon, contentDescription = null, tint = ZyneTextMuted, modifier = Modifier.size(28.dp))
        }
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(14.dp))
        Text(title, style = MaterialTheme.typography.titleMedium, color = ZyneTextPrimary)
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.height(4.dp))
        Text(message, style = MaterialTheme.typography.bodySmall, color = ZyneTextMuted, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** Reusable inline error state — icon + message + optional retry, never a silent failure. */
@Composable
fun ZyneErrorState(
    message: String,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null
) {
    ZyneSoftCard(modifier = modifier, containerColor = ZyneRedBg) {
        androidx.compose.foundation.layout.Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(10.dp)
        ) {
            androidx.compose.material3.Icon(
                androidx.compose.material.icons.Icons.Default.ErrorOutline,
                contentDescription = null,
                tint = ZyneRed,
                modifier = Modifier.size(20.dp)
            )
            Text(message, style = MaterialTheme.typography.bodySmall, color = ZyneRed, modifier = Modifier.weight(1f))
            if (onRetry != null) {
                Text(
                    "Retry",
                    style = MaterialTheme.typography.labelLarge,
                    color = ZyneRed,
                    modifier = Modifier.clickable { onRetry() }
                )
            }
        }
    }
}
