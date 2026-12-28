package com.nairaguard.com.ng.ui

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.nairaguard.com.ng.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun NairaGuardSplashScreen(
    onSplashFinished: () -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current

    // Respect Android system reduced-motion setting (equivalent to CSS prefers-reduced-motion)
    val reduceMotion = remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) == 0f
        } catch (_: SecurityException) {
            false
        }
    }

    // GPU-friendly entrance + one-time pulse/glow animation states
    val logoScale = remember { Animatable(if (reduceMotion) 1f else 0.85f) }
    val logoAlpha = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val haloScale = remember { Animatable(if (reduceMotion) 1.0f else 0.92f) }
    val haloAlpha = remember { Animatable(if (reduceMotion) 0.30f else 0f) }
    val textAlpha = remember { Animatable(if (reduceMotion) 1f else 0f) }
    val textOffsetYDp = remember { Animatable(if (reduceMotion) 0f else 14f) }
    val progress = remember { Animatable(if (reduceMotion) 1f else 0f) }

    LaunchedEffect(reduceMotion) {
        val startTime = System.currentTimeMillis()

        if (!reduceMotion) {
            // Smooth 700ms ease-out entrance: fade-in + subtle scale-up (0.85 -> 1.0)
            val entranceJob = launch {
                launch {
                    logoAlpha.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 700, easing = LinearOutSlowInEasing)
                    )
                }
                launch {
                    logoScale.animateTo(
                        targetValue = 1f,
                        animationSpec = tween(durationMillis = 700, easing = LinearOutSlowInEasing)
                    )
                }
                launch {
                    haloAlpha.animateTo(
                        targetValue = 0.55f,
                        animationSpec = tween(durationMillis = 700, easing = LinearOutSlowInEasing)
                    )
                }
                launch {
                    haloScale.animateTo(
                        targetValue = 1.06f,
                        animationSpec = tween(durationMillis = 700, easing = LinearOutSlowInEasing)
                    )
                }
                launch {
                    delay(180L)
                    launch {
                        textAlpha.animateTo(
                            targetValue = 1f,
                            animationSpec = tween(durationMillis = 520, easing = LinearOutSlowInEasing)
                        )
                    }
                    launch {
                        textOffsetYDp.animateTo(
                            targetValue = 0f,
                            animationSpec = tween(durationMillis = 520, easing = LinearOutSlowInEasing)
                        )
                    }
                }
            }

            // Progress bar animates smoothly across 4.8 seconds
            launch {
                progress.animateTo(1f, animationSpec = tween(4800, easing = LinearEasing))
            }

            // Gentle one-time pulse & glow settle after entrance completes
            entranceJob.join()
            launch {
                logoScale.animateTo(
                    targetValue = 1.045f,
                    animationSpec = tween(durationMillis = 280, easing = FastOutSlowInEasing)
                )
                logoScale.animateTo(
                    targetValue = 1f,
                    animationSpec = tween(durationMillis = 340, easing = LinearOutSlowInEasing)
                )
            }
            launch {
                haloScale.animateTo(
                    targetValue = 1.14f,
                    animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing)
                )
                haloScale.animateTo(
                    targetValue = 1.0f,
                    animationSpec = tween(durationMillis = 480, easing = LinearOutSlowInEasing)
                )
            }
            launch {
                haloAlpha.animateTo(
                    targetValue = 0.65f,
                    animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing)
                )
                haloAlpha.animateTo(
                    targetValue = 0.30f,
                    animationSpec = tween(durationMillis = 480, easing = LinearOutSlowInEasing)
                )
            }
        }

        // Delay transition to the home screen by 5 seconds total
        val elapsed = System.currentTimeMillis() - startTime
        val remaining = (5000L - elapsed).coerceAtLeast(0L)
        delay(remaining)
        onSplashFinished()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF071B11),
                        Color(0xFF09140F),
                        Color(0xFF050706)
                    )
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.padding(24.dp)
        ) {
            // Animated Logo Container
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(175.dp)
            ) {
                // One-time golden ash glow halo (GPU-composited via graphicsLayer)
                Box(
                    modifier = Modifier
                        .size(145.dp)
                        .graphicsLayer {
                            scaleX = haloScale.value
                            scaleY = haloScale.value
                            alpha = haloAlpha.value
                        }
                        .clip(CircleShape)
                        .background(
                            Brush.radialGradient(
                                colors = listOf(
                                    Color(0xFFEAB308).copy(alpha = 0.35f),
                                    Color(0xFFA8B2BC).copy(alpha = 0.20f),
                                    Color.Transparent
                                )
                            )
                        )
                )

                // Secondary soft glow border (GPU-composited via graphicsLayer)
                Box(
                    modifier = Modifier
                        .size(125.dp)
                        .graphicsLayer {
                            scaleX = logoScale.value
                            scaleY = logoScale.value
                            alpha = logoAlpha.value
                        }
                        .clip(CircleShape)
                        .border(
                            width = 1.5.dp,
                            color = Color(0xFFEAB308).copy(alpha = 0.4f),
                            shape = CircleShape
                        )
                )

                // Brand Shield Logo (from uploaded asset, GPU-composited via graphicsLayer)
                Image(
                    painter = painterResource(id = R.drawable.ic_brand_logo),
                    contentDescription = "NairaGuard Logo",
                    modifier = Modifier
                        .size(110.dp)
                        .graphicsLayer {
                            scaleX = logoScale.value
                            scaleY = logoScale.value
                            alpha = logoAlpha.value
                        }
                )
            }

            Spacer(modifier = Modifier.height(28.dp))

            // Brand Typography
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.graphicsLayer {
                    alpha = textAlpha.value
                    translationY = with(density) { textOffsetYDp.value.dp.toPx() }
                }
            ) {
                // Naira in Ash/Gray and Guard in Yellow/Gold
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "Naira",
                        fontWeight = FontWeight.Black,
                        fontSize = 34.sp,
                        letterSpacing = 1.sp,
                        color = Color(0xFFA8B2BC) // Ash / Gray
                    )
                    Text(
                        text = "Guard",
                        fontWeight = FontWeight.Black,
                        fontSize = 34.sp,
                        letterSpacing = 1.sp,
                        color = Color(0xFFEAB308) // Yellow / Gold
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                Text(
                    text = "Smarter Sales, Safer Margins",
                    fontWeight = FontWeight.Medium,
                    fontSize = 15.sp,
                    letterSpacing = 0.5.sp,
                    color = Color(0xFFCBD5E1)
                )

                Spacer(modifier = Modifier.height(36.dp))

                // Sleek loading progress bar
                Box(
                    modifier = Modifier
                        .width(180.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color.White.copy(alpha = 0.1f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(progress.value)
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        Color(0xFFA8B2BC),
                                        Color(0xFFEAB308),
                                        Color(0xFF008B54)
                                    )
                                )
                            )
                    )
                }
            }
        }
    }
}
