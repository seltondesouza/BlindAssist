package com.blindassist.app

data class DetectedObject(
    val name: String,
    val confidence: Float,
    // normalized 0..1 relative to frame
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float
) {
    val area get() = width * height

    fun horizontalPosition(): String = when {
        centerX < 0.20f -> "muito à sua esquerda"
        centerX < 0.40f -> "à sua esquerda"
        centerX < 0.60f -> "à sua frente"
        centerX < 0.80f -> "à sua direita"
        else             -> "muito à sua direita"
    }

    fun verticalPosition(): String = when {
        centerY < 0.30f -> "ao nível da cabeça"
        centerY < 0.65f -> "ao nível da cintura"
        else             -> "ao nível do chão"
    }

    fun distance(): String = when {
        area > 0.25f -> "muito perto"
        area > 0.10f -> "perto"
        area > 0.03f -> "à frente"
        else         -> "ao longe"
    }
}
