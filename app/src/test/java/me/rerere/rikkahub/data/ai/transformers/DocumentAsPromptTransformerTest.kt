package me.rerere.rikkahub.data.ai.transformers

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentAsPromptTransformerTest {

    @Test
    fun `page images sent when enabled and model supports images`() {
        assertTrue(
            DocumentAsPromptTransformer.shouldSendPdfPageImages(
                enabledInSettings = true,
                modelSupportsImages = true,
            )
        )
    }

    @Test
    fun `page images not sent when disabled in settings`() {
        assertFalse(
            DocumentAsPromptTransformer.shouldSendPdfPageImages(
                enabledInSettings = false,
                modelSupportsImages = true,
            )
        )
    }

    @Test
    fun `page images not sent for non-vision models`() {
        assertFalse(
            DocumentAsPromptTransformer.shouldSendPdfPageImages(
                enabledInSettings = true,
                modelSupportsImages = false,
            )
        )
        assertFalse(
            DocumentAsPromptTransformer.shouldSendPdfPageImages(
                enabledInSettings = false,
                modelSupportsImages = false,
            )
        )
    }
}
