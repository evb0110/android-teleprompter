package com.evb.lensline.ui

import android.animation.ObjectAnimator
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.animation.DecelerateInterpolator
import android.widget.ScrollView
import android.widget.TextView
import com.evb.lensline.tracking.ScriptDocument

class TeleprompterPresenter(
    private val document: ScriptDocument,
    private val scrollView: ScrollView,
    private val textView: TextView,
    private val readingLineFraction: Float,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var animator: ObjectAnimator? = null
    private var displayedPosition = -1
    private var targetPosition = 0
    private var cursorAdvanceScheduled = false
    private val advanceCursor = object : Runnable {
        override fun run() {
            cursorAdvanceScheduled = false
            if (displayedPosition >= targetPosition) return

            renderPosition(displayedPosition + 1, animateScroll = true)
            scheduleCursorAdvance()
        }
    }

    init {
        showPosition(0, animate = false)
    }

    fun showPosition(position: Int, animate: Boolean = true) {
        val safePosition = position.coerceIn(0, document.tokens.size)
        targetPosition = safePosition
        if (!animate || safePosition <= displayedPosition) {
            handler.removeCallbacks(advanceCursor)
            cursorAdvanceScheduled = false
            renderPosition(safePosition, animateScroll = animate)
            return
        }
        if (safePosition == displayedPosition) return

        // Speech recognizers update in uneven chunks. Walk through those chunks one
        // word at a time so the reading cursor stays legible without slowing matching.
        if (!cursorAdvanceScheduled) {
            renderPosition(displayedPosition + 1, animateScroll = true)
            scheduleCursorAdvance()
        }
    }

    private fun scheduleCursorAdvance() {
        if (displayedPosition >= targetPosition || cursorAdvanceScheduled) return
        val remainingWords = targetPosition - displayedPosition
        val delay = when {
            remainingWords >= 8 -> 38L
            remainingWords >= 4 -> 52L
            else -> 72L
        }
        cursorAdvanceScheduled = true
        handler.postDelayed(advanceCursor, delay)
    }

    private fun renderPosition(position: Int, animateScroll: Boolean) {
        val safePosition = position.coerceIn(0, document.tokens.size)
        if (safePosition == displayedPosition) return
        displayedPosition = safePosition

        val styled = SpannableString(document.original)
        styled.setSpan(
            ForegroundColorSpan(Color.rgb(220, 225, 232)),
            0,
            styled.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
        )

        val activeStartIndex = safePosition.coerceAtMost(document.tokens.lastIndex)
        val activeEndIndex = activeStartIndex

        if (activeStartIndex > 0) {
            val spokenEnd = document.tokens[activeStartIndex - 1].sourceEnd
            styled.setSpan(
                ForegroundColorSpan(Color.rgb(104, 111, 121)),
                0,
                spokenEnd.coerceAtMost(styled.length),
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

        if (document.tokens.isNotEmpty()) {
            val activeStart = document.tokens[activeStartIndex].sourceStart
            val activeEnd = document.tokens[activeEndIndex].sourceEnd
            styled.setSpan(
                ForegroundColorSpan(Color.rgb(89, 225, 194)),
                activeStart,
                activeEnd,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }

        textView.text = styled
        textView.post {
            scrollToPosition(safePosition, animateScroll)
        }
    }

    private fun scrollToPosition(position: Int, animate: Boolean) {
        if (document.tokens.isEmpty() || textView.layout == null) return
        val markerPosition = position.coerceAtMost(document.tokens.lastIndex)
        val token = document.tokens[markerPosition.coerceAtMost(document.tokens.lastIndex)]
        val line = textView.layout.getLineForOffset(token.sourceStart)
        val lineTop = textView.layout.getLineTop(line)
        val readingLine = (scrollView.height * readingLineFraction).toInt()
        val target = (textView.paddingTop + lineTop - readingLine)
            .coerceIn(0, maxOf(0, textView.height - scrollView.height))
        animator?.cancel()
        if (!animate) {
            scrollView.scrollTo(0, target)
            return
        }
        animator = ObjectAnimator.ofInt(scrollView, "scrollY", scrollView.scrollY, target).apply {
            duration = 280
            interpolator = DecelerateInterpolator()
            start()
        }
    }
}
