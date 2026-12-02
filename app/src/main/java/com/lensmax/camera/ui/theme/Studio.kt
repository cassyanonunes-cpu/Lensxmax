package com.lensmax.camera.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.lensmax.camera.R

/**
 * Identidade "Estúdio": editorial, preto e branco, um único verde-limão de destaque.
 * Space Grotesk para números e títulos; Inter para o resto. Fontes embutidas (funcionam offline).
 */
object Studio {
    val Ink = Color(0xFF0B0B0B)        // preto
    val Paper = Color(0xFFFFFFFF)      // branco
    val Lime = Color(0xFFC8F03C)       // destaque (sempre com texto preto em cima)
    val Fog = Color(0xFFEDEDED)        // trilhos, divisórias no claro
    val Mute = Color(0xFF5C5C5C)       // texto secundário no claro (≥4.5:1 no branco)
    val Ash = Color(0xFF9A9A9A)        // texto secundário no escuro (≥4.5:1 no preto)
    val Line = Color(0xFF3A3A3A)       // contornos no escuro
    val Scrim = Color(0x8C000000)      // fundos translúcidos sobre o visor
    val Danger = Color(0xFFD93025)

    val Display = FontFamily(
        Font(R.font.space_grotesk_500, FontWeight.Medium),
        Font(R.font.space_grotesk_700, FontWeight.Bold),
    )
    val Body = FontFamily(
        Font(R.font.inter_400, FontWeight.Normal),
        Font(R.font.inter_500, FontWeight.Medium),
        Font(R.font.inter_600, FontWeight.SemiBold),
    )
}

@Composable
fun LensmaxTheme(content: @Composable () -> Unit) {
    val base = Typography()
    fun TextStyle.body() = copy(fontFamily = Studio.Body)
    fun TextStyle.display() = copy(fontFamily = Studio.Display, fontWeight = FontWeight.Bold)
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Studio.Lime,
            onPrimary = Studio.Ink,
            background = Studio.Ink,
            surface = Studio.Paper,
            onSurface = Studio.Ink,
            surfaceContainerHigh = Studio.Paper,
            onSurfaceVariant = Studio.Mute,
        ),
        typography = Typography(
            displayLarge = base.displayLarge.display(),
            headlineSmall = base.headlineSmall.display(),
            titleLarge = base.titleLarge.display(),
            titleMedium = base.titleMedium.body(),
            bodyLarge = base.bodyLarge.body(),
            bodyMedium = base.bodyMedium.body(),
            bodySmall = base.bodySmall.body(),
            labelLarge = base.labelLarge.body().copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
            labelMedium = base.labelMedium.body(),
            labelSmall = base.labelSmall.body(),
        ),
        content = content,
    )
}
