package dev.a55.lens

/** Navigation overview activates at this main-relative zoom. */
internal const val NAVIGATION_ZOOM = 10f

/**
 * Round zoom stops relative to the main camera (1x). The widest optical ratio
 * is prepended at runtime from the discovered topology.
 */
internal val stops = floatArrayOf(1f, 2f, 3f, 5f, 10f, 20f, 30f, 50f, 100f)
