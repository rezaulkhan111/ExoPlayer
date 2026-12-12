/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.google.android.exoplayer2.text.ttml

import android.graphics.Typeface
import android.text.Layout
import androidx.annotation.IntDef
import com.google.android.exoplayer2.text.span.TextAnnotation
import com.google.errorprone.annotations.CanIgnoreReturnValue

/** Style object of a TtmlNode */
internal class TtmlStyle {

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(
      flag = true,
      value = [UNSPECIFIED, STYLE_NORMAL, STYLE_BOLD, STYLE_ITALIC, STYLE_BOLD_ITALIC]
  )
  annotation class StyleFlags

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(UNSPECIFIED, FONT_SIZE_UNIT_PIXEL, FONT_SIZE_UNIT_EM, FONT_SIZE_UNIT_PERCENT)
  annotation class FontSizeUnit

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(UNSPECIFIED, OFF, ON)
  private annotation class OptionalBoolean

  @MustBeDocumented
  @Retention(AnnotationRetention.SOURCE)
  @Target(
      AnnotationTarget.FIELD,
      AnnotationTarget.FUNCTION,
      AnnotationTarget.PROPERTY_GETTER,
      AnnotationTarget.PROPERTY_SETTER,
      AnnotationTarget.VALUE_PARAMETER,
      AnnotationTarget.LOCAL_VARIABLE,
      AnnotationTarget.TYPE
  )
  @IntDef(UNSPECIFIED, RUBY_TYPE_CONTAINER, RUBY_TYPE_BASE, RUBY_TYPE_TEXT, RUBY_TYPE_DELIMITER)
  annotation class RubyType

  @get:JvmName("getFontFamily") var fontFamily: String? = null
    private set

  private var fontColorInt: Int = 0
  @get:JvmName("hasFontColor") var hasFontColor: Boolean = false
    private set

  private var backgroundColorInt: Int = 0
  @get:JvmName("hasBackgroundColor") var hasBackgroundColor: Boolean = false
    private set

  @OptionalBoolean private var linethrough: Int = UNSPECIFIED
  @OptionalBoolean private var underline: Int = UNSPECIFIED
  @OptionalBoolean private var bold: Int = UNSPECIFIED
  @OptionalBoolean private var italic: Int = UNSPECIFIED

  @get:FontSizeUnit
  @set:FontSizeUnit
  @get:JvmName("getFontSizeUnit")
  var fontSizeUnit: Int = UNSPECIFIED
    private set

  @get:JvmName("getFontSize") var fontSize: Float = 0f
    private set

  @get:JvmName("getId") var id: String? = null
    private set

  @get:RubyType
  @set:RubyType
  @get:JvmName("getRubyType")
  var rubyType: Int = UNSPECIFIED
    private set

  @get:JvmName("getRubyPosition")
  var rubyPosition: Int = TextAnnotation.POSITION_UNKNOWN
    private set

  @get:JvmName("getTextAlign") var textAlign: Layout.Alignment? = null
    private set

  @get:JvmName("getMultiRowAlign") var multiRowAlign: Layout.Alignment? = null
    private set

  @OptionalBoolean private var textCombine: Int = UNSPECIFIED

  @get:JvmName("getTextEmphasis") var textEmphasis: TextEmphasis? = null
    private set

  @get:JvmName("getShearPercentage") var shearPercentage: Float = UNSPECIFIED_SHEAR
    private set

  @StyleFlags
  fun getStyle(): Int {
    if (bold == UNSPECIFIED && italic == UNSPECIFIED) {
      return UNSPECIFIED
    }
    return (if (bold == ON) STYLE_BOLD else STYLE_NORMAL) or
        (if (italic == ON) STYLE_ITALIC else STYLE_NORMAL)
  }

  fun isLinethrough(): Boolean {
    return linethrough == ON
  }

  @CanIgnoreReturnValue
  fun setLinethrough(linethrough: Boolean): TtmlStyle {
    this.linethrough = if (linethrough) ON else OFF
    return this
  }

  fun isUnderline(): Boolean {
    return underline == ON
  }

  @CanIgnoreReturnValue
  fun setUnderline(underline: Boolean): TtmlStyle {
    this.underline = if (underline) ON else OFF
    return this
  }

  @CanIgnoreReturnValue
  fun setBold(bold: Boolean): TtmlStyle {
    this.bold = if (bold) ON else OFF
    return this
  }

  @CanIgnoreReturnValue
  fun setItalic(italic: Boolean): TtmlStyle {
    this.italic = if (italic) ON else OFF
    return this
  }

  @CanIgnoreReturnValue
  fun setFontFamily(fontFamily: String?): TtmlStyle {
    this.fontFamily = fontFamily
    return this
  }

  fun getFontColor(): Int {
    check(hasFontColor) { "Font color has not been defined." }
    return fontColorInt
  }

  @CanIgnoreReturnValue
  fun setFontColor(fontColor: Int): TtmlStyle {
    this.fontColorInt = fontColor
    hasFontColor = true
    return this
  }

  fun getBackgroundColor(): Int {
    check(hasBackgroundColor) { "Background color has not been defined." }
    return backgroundColorInt
  }

  @CanIgnoreReturnValue
  fun setBackgroundColor(backgroundColor: Int): TtmlStyle {
    this.backgroundColorInt = backgroundColor
    hasBackgroundColor = true
    return this
  }

  @CanIgnoreReturnValue
  fun setShearPercentage(shearPercentage: Float): TtmlStyle {
    this.shearPercentage = shearPercentage
    return this
  }

  @CanIgnoreReturnValue
  fun chain(ancestor: TtmlStyle?): TtmlStyle {
    return inherit(ancestor, true)
  }

  @CanIgnoreReturnValue
  fun inherit(ancestor: TtmlStyle?): TtmlStyle {
    return inherit(ancestor, false)
  }

  @CanIgnoreReturnValue
  private fun inherit(ancestor: TtmlStyle?, chaining: Boolean): TtmlStyle {
    if (ancestor != null) {
      if (!hasFontColor && ancestor.hasFontColor) {
        setFontColor(ancestor.fontColorInt)
      }
      if (bold == UNSPECIFIED) {
        bold = ancestor.bold
      }
      if (italic == UNSPECIFIED) {
        italic = ancestor.italic
      }
      if (fontFamily == null && ancestor.fontFamily != null) {
        fontFamily = ancestor.fontFamily
      }
      if (linethrough == UNSPECIFIED) {
        linethrough = ancestor.linethrough
      }
      if (underline == UNSPECIFIED) {
        underline = ancestor.underline
      }
      if (rubyPosition == TextAnnotation.POSITION_UNKNOWN) {
        rubyPosition = ancestor.rubyPosition
      }
      if (textAlign == null && ancestor.textAlign != null) {
        textAlign = ancestor.textAlign
      }
      if (multiRowAlign == null && ancestor.multiRowAlign != null) {
        multiRowAlign = ancestor.multiRowAlign
      }
      if (textCombine == UNSPECIFIED) {
        textCombine = ancestor.textCombine
      }
      if (fontSizeUnit == UNSPECIFIED) {
        fontSizeUnit = ancestor.fontSizeUnit
        fontSize = ancestor.fontSize
      }
      if (textEmphasis == null) {
        textEmphasis = ancestor.textEmphasis
      }
      if (shearPercentage == UNSPECIFIED_SHEAR) {
        shearPercentage = ancestor.shearPercentage
      }
      if (chaining && !hasBackgroundColor && ancestor.hasBackgroundColor) {
        setBackgroundColor(ancestor.backgroundColorInt)
      }
      if (chaining && rubyType == UNSPECIFIED && ancestor.rubyType != UNSPECIFIED) {
        rubyType = ancestor.rubyType
      }
    }
    return this
  }

  @CanIgnoreReturnValue
  fun setId(id: String?): TtmlStyle {
    this.id = id
    return this
  }

  @CanIgnoreReturnValue
  fun setRubyType(@RubyType rubyType: Int): TtmlStyle {
    this.rubyType = rubyType
    return this
  }

  @CanIgnoreReturnValue
  fun setRubyPosition(@TextAnnotation.Position position: Int): TtmlStyle {
    this.rubyPosition = position
    return this
  }

  @CanIgnoreReturnValue
  fun setTextAlign(textAlign: Layout.Alignment?): TtmlStyle {
    this.textAlign = textAlign
    return this
  }

  @CanIgnoreReturnValue
  fun setMultiRowAlign(multiRowAlign: Layout.Alignment?): TtmlStyle {
    this.multiRowAlign = multiRowAlign
    return this
  }

  fun getTextCombine(): Boolean {
    return textCombine == ON
  }

  @CanIgnoreReturnValue
  fun setTextCombine(combine: Boolean): TtmlStyle {
    this.textCombine = if (combine) ON else OFF
    return this
  }

  @CanIgnoreReturnValue
  fun setTextEmphasis(textEmphasis: TextEmphasis?): TtmlStyle {
    this.textEmphasis = textEmphasis
    return this
  }

  @CanIgnoreReturnValue
  fun setFontSize(fontSize: Float): TtmlStyle {
    this.fontSize = fontSize
    return this
  }

  @CanIgnoreReturnValue
  fun setFontSizeUnit(fontSizeUnit: Int): TtmlStyle {
    this.fontSizeUnit = fontSizeUnit
    return this
  }

  companion object {
    const val UNSPECIFIED = -1
    const val UNSPECIFIED_SHEAR = Float.MAX_VALUE

    const val STYLE_NORMAL = Typeface.NORMAL
    const val STYLE_BOLD = Typeface.BOLD
    const val STYLE_ITALIC = Typeface.ITALIC
    const val STYLE_BOLD_ITALIC = Typeface.BOLD_ITALIC

    const val FONT_SIZE_UNIT_PIXEL = 1
    const val FONT_SIZE_UNIT_EM = 2
    const val FONT_SIZE_UNIT_PERCENT = 3

    private const val OFF = 0
    private const val ON = 1

    const val RUBY_TYPE_CONTAINER = 1
    const val RUBY_TYPE_BASE = 2
    const val RUBY_TYPE_TEXT = 3
    const val RUBY_TYPE_DELIMITER = 4
  }
}
