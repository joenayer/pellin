package com.flowdictation.android

import android.content.Context
import android.content.res.ColorStateList
import android.util.TypedValue
import androidx.annotation.AttrRes
import androidx.annotation.ColorInt
import androidx.core.content.ContextCompat

/**
 * Resolves the colour roles of the active scheme from a themed context (an activity, or
 * WrenScheme.themedContext for the bubble and notifications). Code must use these instead of
 * R.color.wren_*: the colour resources are the default scheme only, the attributes follow the
 * saved one. The live red is the exception: it is scheme independent and stays a resource.
 */
object WrenColors {
    @ColorInt
    fun of(context: Context, @AttrRes attr: Int): Int {
        val value = TypedValue()
        check(context.theme.resolveAttribute(attr, value, true)) { "Wren colour attribute is not set on this theme" }
        return if (value.type >= TypedValue.TYPE_FIRST_COLOR_INT && value.type <= TypedValue.TYPE_LAST_COLOR_INT) value.data
        else ContextCompat.getColor(context, value.resourceId)
    }

    fun stateList(context: Context, @AttrRes attr: Int): ColorStateList = ColorStateList.valueOf(of(context, attr))

    @ColorInt fun paper(c: Context) = of(c, R.attr.wrenPaper)
    @ColorInt fun paperSunk(c: Context) = of(c, R.attr.wrenPaperSunk)
    @ColorInt fun raised(c: Context) = of(c, R.attr.wrenRaised)
    @ColorInt fun ink(c: Context) = of(c, R.attr.wrenInk)
    @ColorInt fun inkMuted(c: Context) = of(c, R.attr.wrenInkMuted)
    @ColorInt fun inkTentative(c: Context) = of(c, R.attr.wrenInkTentative)
    @ColorInt fun line(c: Context) = of(c, R.attr.wrenLine)
    @ColorInt fun lineStrong(c: Context) = of(c, R.attr.wrenLineStrong)
    @ColorInt fun check(c: Context) = of(c, R.attr.wrenCheck)
    @ColorInt fun accent(c: Context) = of(c, R.attr.wrenAccent)
    @ColorInt fun accentText(c: Context) = of(c, R.attr.wrenAccentText)
    @ColorInt fun onAccent(c: Context) = of(c, R.attr.wrenOnAccent)
    @ColorInt fun accentContainer(c: Context) = of(c, R.attr.wrenAccentContainer)
    @ColorInt fun onAccentContainer(c: Context) = of(c, R.attr.wrenOnAccentContainer)
    @ColorInt fun focus(c: Context) = of(c, R.attr.wrenFocus)
    @ColorInt fun selection(c: Context) = of(c, R.attr.wrenSelection)
    @ColorInt fun discIdle(c: Context) = of(c, R.attr.wrenDiscIdle)
    @ColorInt fun onDiscIdle(c: Context) = of(c, R.attr.wrenOnDiscIdle)

    /** Scheme independent: only a live disc, its ring and the tally dot may use these. */
    @ColorInt fun live(c: Context) = ContextCompat.getColor(c, R.color.wren_live)
    @ColorInt fun onLive(c: Context) = ContextCompat.getColor(c, R.color.wren_on_live)
    @ColorInt fun liveRing(c: Context) = ContextCompat.getColor(c, R.color.wren_live_ring)
}
