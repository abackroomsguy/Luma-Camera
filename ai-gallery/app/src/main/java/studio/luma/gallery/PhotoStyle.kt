package studio.luma.gallery

internal enum class PhotoStyle(val key: String, val label: String, val local: Map<String, Float>) {
    AUTHENTIC("authentic", "Authentic", emptyMap()),
    SIGNATURE("signature", "Luma Signature", mapOf("Highlights" to -.20f, "Shadows" to .16f, "Vibrance" to .13f, "Clarity" to .09f)),
    VIVID("vivid", "Vivid", mapOf("Contrast" to .12f, "Vibrance" to .25f, "Highlights" to -.12f)),
    CINEMATIC("cinematic", "Cinematic", mapOf("Blacks" to .13f, "Highlights" to -.25f, "Vibrance" to -.14f, "Temperature" to .10f)),
    PORTRAIT("portrait", "Portrait", mapOf("Shadows" to .12f, "Highlights" to -.12f, "Temperature" to .06f, "Noise reduction" to .10f)),
    NIGHT("night", "Night", mapOf("Shadows" to .12f, "Highlights" to -.27f, "Noise reduction" to .28f, "Vibrance" to -.12f)),
    AVIATION("aviation", "Aviation", mapOf("Dehaze" to .09f, "Clarity" to .16f, "Highlights" to -.17f)),
    FILM("film", "Film", mapOf("Blacks" to .13f, "Highlights" to -.18f, "Vibrance" to -.13f, "Temperature" to .08f));

    fun blend(levels: Map<String, Float>, strength: Float): Map<String, Float> {
        if (strength == 0f || local.isEmpty()) return levels
        return levels.toMutableMap().apply {
            local.forEach { (key, value) ->
                put(key, ((get(key) ?: 0f) + value * strength).coerceIn(-1f, 1f))
            }
        }
    }

    companion object {
        fun lookup(key: String) = entries.firstOrNull { it.key == key } ?: AUTHENTIC
    }
}
