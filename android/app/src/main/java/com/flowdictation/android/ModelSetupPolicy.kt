package com.flowdictation.android

/** First-run setup is based on installed usable models, with an explicit pending state for restart recovery. */
object ModelSetupPolicy {
    fun showSetup(availableModelIds: Set<String>, setupPending: Boolean): Boolean =
        availableModelIds.isEmpty() || setupPending

    /** Keep a user's working model when it remains available; otherwise choose the completed recommendation. */
    fun selectedAfterSetup(currentModelId: String, availableModelIds: Set<String>, recommendedModelId: String): String =
        currentModelId.takeIf { it in availableModelIds } ?: recommendedModelId

    /**
     * The setup success line, built from the selection actually applied:
     * the recommended model keeps the original sentence, and any other
     * kept model is named instead of claiming Parakeet was selected.
     */
    fun setupReadyMessage(selectedModelId: String): String =
        if (selectedModelId == ModelCatalog.RECOMMENDED_MODEL_ID) {
            "Recommended speech setup is ready. Parakeet is selected for dictation."
        } else {
            val name = ModelCatalog.spec(selectedModelId)?.displayName ?: selectedModelId
            "Recommended speech setup is ready. $name is still selected for dictation."
        }
}
