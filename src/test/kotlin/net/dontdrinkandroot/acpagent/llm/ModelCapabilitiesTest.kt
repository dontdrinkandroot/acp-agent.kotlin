package net.dontdrinkandroot.acpagent.llm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelCapabilitiesTest {

    @Test
    fun `the default capability set is empty and fail-closed`() {
        assertEquals(ModelCapabilities(image = false, file = false), ModelCapabilities())
        assertFalse(ModelCapabilities().image)
        assertFalse(ModelCapabilities().file)
        assertEquals("the selected model", ModelCapabilities().modelLabel)
    }

    @Test
    fun `missing model info yields no capabilities`() {
        assertEquals(ModelCapabilities(), ModelCapabilities.of(null))
    }

    @Test
    fun `the catalog modalities map to the image and file flags`() {
        val model = OpenRouterModel(
            id = "vendor/model",
            architecture = OpenRouterModelArchitecture(inputModalities = listOf("text", "image", "file")),
        )
        val capabilities = ModelCapabilities.of(model)
        assertTrue(capabilities.image)
        assertTrue(capabilities.file)
        assertEquals("vendor/model", capabilities.modelId)
        assertEquals("model 'vendor/model'", capabilities.modelLabel)
    }

    @Test
    fun `a model without a matching modality gets only the listed ones`() {
        val textOnly = OpenRouterModel(
            id = "vendor/text",
            architecture = OpenRouterModelArchitecture(inputModalities = listOf("text"))
        )
        assertFalse(ModelCapabilities.of(textOnly).image)
        assertFalse(ModelCapabilities.of(textOnly).file)
        val imageOnly = OpenRouterModel(
            id = "vendor/vision",
            architecture = OpenRouterModelArchitecture(inputModalities = listOf("text", "image"))
        )
        assertTrue(ModelCapabilities.of(imageOnly).image)
        assertFalse(ModelCapabilities.of(imageOnly).file)
    }
}
