package net.dontdrinkandroot.acpagent.llm

/**
 * The input modalities of the selected model the media tools gate on, read from the
 * OpenRouter catalog (`architecture.inputModalities`). Fail-closed: a construction path
 * without model info gets the empty set, so the tools refuse rather than send media to a
 * model they cannot vouch for.
 */
public data class ModelCapabilities(
    val image: Boolean = false,
    val file: Boolean = false,
    /** The model id named in a refusal message, when known. */
    val modelId: String? = null,
) {
    /** How a refusal names the model: its id when known, "the selected model" otherwise. */
    public val modelLabel: String
        get() = modelId?.takeIf { it.isNotBlank() }?.let { "model '$it'" } ?: "the selected model"

    public companion object
}

/** The capabilities of [model] from the catalog's `inputModalities`, or the empty set for null. */
internal fun ModelCapabilities.Companion.of(model: OpenRouterModel?): ModelCapabilities =
    if (model == null) {
        ModelCapabilities()
    } else {
        val modalities = model.architecture?.inputModalities ?: emptyList()
        ModelCapabilities(
            image = "image" in modalities,
            file = "file" in modalities,
            modelId = model.id,
        )
    }
