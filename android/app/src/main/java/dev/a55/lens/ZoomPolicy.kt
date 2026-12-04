package dev.a55.lens

internal const val MAIN_HANDOFF = 2f
internal fun usesUltrawide(zoom: Float) = zoom < MAIN_HANDOFF

internal const val NAVIGATION_ZOOM = 10f
