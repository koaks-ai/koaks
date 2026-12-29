package org.koaks.common.annotation

import kotlin.test.Test
import kotlin.test.assertFalse

class ExperimentalKoaksApiTest {
    @ExperimentalKoaksApi
    private class Preview

    @Test
    @OptIn(ExperimentalKoaksApi::class)
    fun optedInCodeCanUseTheDeclarationWithoutARuntimeMarker() {
        val annotations = Preview::class.java.declaredAnnotations
        assertFalse(annotations.any { it.annotationClass.simpleName == "ExperimentalKoaksApi" })
    }
}
