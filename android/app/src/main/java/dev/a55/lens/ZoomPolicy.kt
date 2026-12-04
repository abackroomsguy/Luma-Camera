package dev.a55.lens

internal const val MAIN_HANDOFF = 5f
internal fun usesUltrawide(zoom: Float) = zoom < MAIN_HANDOFF
