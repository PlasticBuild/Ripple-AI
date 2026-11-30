/*
 *
 *  * Copyright (C) 2025 AKS-Labs (original author)
 *  *
 *  * This program is free software: you can redistribute it and/or modify
 *  * it under the terms of the GNU General Public License as published by
 *  * the Free Software Foundation, either version 3 of the License, or
 *  * (at your option) any later version.
 *  *
 *  * This program is distributed in the hope that it will be useful,
 *  * but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  * GNU General Public License for more details.
 *  *
 *  * You should have received a copy of the GNU General Public License
 *  * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 *
 */

package com.plasticbuild.ripple.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.plasticbuild.ripple.AppFont

// Set of Material typography styles to start with
val Typography = Typography(
    bodyLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
        letterSpacing = 0.5.sp
    )
    /* Other default text styles to override
    titleLarge = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Normal,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = 0.sp
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.Default,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.5.sp
    )
    */
)

/** Preserve Material sizes and spacing while switching every app text role together. */
internal fun appTypography(font: AppFont): Typography {
    fun TextStyle.withAppFont() = copy(fontFamily = font.family,
        fontWeight = if (font.forceBold) FontWeight.Bold else fontWeight)
    return Typography.copy(
        displayLarge = Typography.displayLarge.withAppFont(),
        displayMedium = Typography.displayMedium.withAppFont(),
        displaySmall = Typography.displaySmall.withAppFont(),
        headlineLarge = Typography.headlineLarge.withAppFont(),
        headlineMedium = Typography.headlineMedium.withAppFont(),
        headlineSmall = Typography.headlineSmall.withAppFont(),
        titleLarge = Typography.titleLarge.withAppFont(),
        titleMedium = Typography.titleMedium.withAppFont(),
        titleSmall = Typography.titleSmall.withAppFont(),
        bodyLarge = Typography.bodyLarge.withAppFont(),
        bodyMedium = Typography.bodyMedium.withAppFont(),
        bodySmall = Typography.bodySmall.withAppFont(),
        labelLarge = Typography.labelLarge.withAppFont(),
        labelMedium = Typography.labelMedium.withAppFont(),
        labelSmall = Typography.labelSmall.withAppFont())
}
