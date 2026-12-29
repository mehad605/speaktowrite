package com.mhm.speaktowrite.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelSecurityAndNamingTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun zipSlipRejectsSiblingPrefixBypass() {
        val modelsDir = tmp.newFolder("models")
        assertTrue(ModelDownloader.isSafeArchiveDestination(modelsDir, "my-model/tokens.txt"))
        assertFalse(ModelDownloader.isSafeArchiveDestination(modelsDir, "../models_evil/pwn.onnx"))
        assertFalse(ModelDownloader.isSafeArchiveDestination(modelsDir, "../../etc/passwd"))
    }

    @Test
    fun sanitizesImportedArchiveNames() {
        assertEquals("moonshine-tiny", ModelImporter.sanitizeModelName("moonshine-tiny.tar.bz2"))
        assertEquals("my_model_v2", ModelImporter.sanitizeModelName("my model/v2.zip"))
    }
}
