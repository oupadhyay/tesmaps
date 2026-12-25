package com.tesmaps.app.ui.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.tesmaps.app.R

/** [filled]: the main button is a solid plate. On black it is an outline, because lit pixels cost battery. */
@Immutable
data class SignPalette(val sign: Color, val legend: Color, val edge: Color, val filled: Boolean) {
    companion object {
        val Blue = SignPalette(Color(0xFF004F8F), Color.White, Color.White, filled = true)
        val Orange = SignPalette(Color(0xFFFF8C24), Color(0xFF17110A), Color(0xFF17110A), filled = true)
        val Black = SignPalette(Color.Black, Color(0xFF5CC4A0), Color(0xFF17493A), filled = false)
        val Details = SignPalette(Color.Black, Color(0xFFC6D0D4), Color(0xFF38444A), filled = false)
    }
}

@OptIn(ExperimentalTextApi::class)
private fun overpass(weight: Int) = Font(
    R.font.overpass,
    FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight)),
)

private val Overpass = FontFamily(overpass(600), overpass(700), overpass(800))

private fun signText(size: Int, line: Int, weight: Int, spacing: TextUnit = TextUnit.Unspecified) = TextStyle(
    fontFamily = Overpass,
    fontWeight = FontWeight(weight),
    fontSize = size.sp,
    lineHeight = line.sp,
    letterSpacing = spacing,
    fontFeatureSettings = "tnum",
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
)

object SignType {
    val Body = signText(18, 26, 600)
    val Tab = signText(18, 26, 700)
    val Name = signText(20, 44, 800)
    val Headline = signText(48, 50, 800, (-0.015).em)
    val Address = signText(20, 26, 700)
    val Code = signText(80, 78, 800, 0.02.em)
    val ChoiceLabel = signText(14, 18, 600)
    val Choice = signText(18, 22, 600)
    val Plate = signText(20, 26, 800)
    val Section = signText(20, 28, 800)
    val Row = signText(17, 22, 600)
    val RowValue = signText(17, 22, 700)
    val Note = signText(14, 20, 600)
}
