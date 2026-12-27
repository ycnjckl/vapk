package com.vapk.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

object UiKit {
    const val BG = 0xFF101418.toInt()
    const val CARD = 0xFF1D2732.toInt()
    const val CARD_FOCUS = 0xFF3B5C8A.toInt()
    const val TEXT = 0xFFF2F5F8.toInt()
    const val MUTED = 0xFFAAB6C3.toInt()
    const val ACCENT = 0xFF5B8DEF.toInt()
    const val DANGER = 0xFFE06C75.toInt()

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun focusableBackground(context: Context, normal: Int = CARD, focused: Int = CARD_FOCUS): StateListDrawable {
        fun shape(color: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(context, 8).toFloat()
            setStroke(dp(context, 2), if (color == focused) ACCENT else 0xFF334155.toInt())
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(focused))
            addState(intArrayOf(android.R.attr.state_pressed), shape(focused))
            addState(intArrayOf(), shape(normal))
        }
    }

    fun textView(context: Context, text: String = "", sizeSp: Float = 18f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(context, 4), 0, dp(context, 4))
        }

    fun button(context: Context, label: String, onLongClick: (() -> Unit)? = null, onClick: () -> Unit): Button =
        Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 19f
            setTextColor(TEXT)
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(context, 18), 0, dp(context, 18), 0)
            background = focusableBackground(context)
            // TV remote navigation only needs focusable; leaving touch-mode focus off lets a
            // single touch tap activate buttons immediately on phones / 卓易通.
            isFocusable = true
            isFocusableInTouchMode = false
            minHeight = dp(context, 56)
            setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener { onLongClick(); true }
        }

    fun rowButton(context: Context, label: String, onClick: () -> Unit): Button =
        button(context, label, null, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 58),
            ).apply { topMargin = dp(context, 6) }
        }

    fun twoLineRowButton(context: Context, title: String, subtitle: String, onClick: () -> Unit): Button =
        button(context, "$title\n$subtitle", null, onClick).apply {
            textSize = 14f
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.05f)
            setPadding(dp(context, 18), dp(context, 6), dp(context, 18), dp(context, 6))
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 96),
            ).apply { topMargin = dp(context, 6) }
        }

    /**
     * Large two-level card used by the "节点与评分" list. Title is bold and prominent; subtitle
     * holds status/test timestamps/endpoint details. Only pool nodes pass clickable=true.
     */
    fun nodeCard(
        context: Context,
        title: String,
        subtitle: String,
        titleColor: Int = TEXT,
        clickable: Boolean = false,
        onClick: (() -> Unit)? = null,
    ): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 18), dp(context, 12), dp(context, 18), dp(context, 12))
        background = focusableBackground(context)
        minimumHeight = dp(context, 112)
        isFocusable = clickable
        isClickable = clickable
        isFocusableInTouchMode = false
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(context, 8) }
        addView(TextView(context).apply {
            text = title
            textSize = 19f
            setTextColor(titleColor)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setLineSpacing(0f, 1.1f)
        })
        addView(TextView(context).apply {
            text = subtitle
            textSize = 14f
            setTextColor(MUTED)
            setLineSpacing(0f, 1.15f)
            setPadding(0, dp(context, 4), 0, 0)
        })
        if (clickable && onClick != null) {
            setOnClickListener { onClick() }
        }
    }

    fun actionButton(context: Context, label: String, onClick: () -> Unit): Button =
        button(context, label, null, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(context, 64),
            ).apply { topMargin = dp(context, 10) }
        }

    fun smallButton(context: Context, label: String, onClick: () -> Unit): Button =
        button(context, label, null, onClick).apply {
            textSize = 14f
            minHeight = dp(context, 42)
            minimumHeight = dp(context, 42)
            setPadding(dp(context, 12), 0, dp(context, 12), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(context, 44), 1f).apply {
                marginStart = dp(context, 4)
                marginEnd = dp(context, 4)
            }
        }

    fun container(context: Context): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(context, 36), dp(context, 24), dp(context, 36), dp(context, 36))
        setBackgroundColor(BG)
    }

    fun dividerSpace(context: Context, height: Int = 10): View = View(context).apply {
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(context, height))
    }
}
