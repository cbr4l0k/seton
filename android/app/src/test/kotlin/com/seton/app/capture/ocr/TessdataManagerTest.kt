package com.seton.app.capture.ocr

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class TessdataManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun bundledEngTraineddataAssetIsLazilyCopiedOnFirstUse() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = tempFolder.newFolder("files")
        val manager = TessdataManager(
            filesDir = filesDir,
            assets = context.assets,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        assertTrue("No languages should be installed before first use", manager.installedLanguages().isEmpty())

        val dataPath = manager.ensureLanguagesAvailable("eng")
        assertEquals(filesDir, dataPath)

        val copied = File(filesDir, "tessdata/eng.traineddata")
        assertTrue("eng.traineddata should be copied to filesDir/tessdata/", copied.isFile)
        assertTrue(
            "Bundled tessdata_fast eng.traineddata should be > 3 MB, was ${copied.length()}",
            copied.length() > 3_000_000L,
        )
        assertEquals(listOf("eng"), manager.installedLanguages())
    }

    @Test
    fun ensureLanguagesAvailableDoesNotRecopyExistingFile() = runTest {
        val filesDir = tempFolder.newFolder("files")
        var openCount = 0
        val manager = TessdataManager(
            filesDir = filesDir,
            assetOpener = {
                openCount++
                ByteArrayInputStream(byteArrayOf(1, 2, 3, 4))
            },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        manager.ensureLanguagesAvailable("eng")
        manager.ensureLanguagesAvailable("eng")
        assertEquals("Bundled asset should only be copied once", 1, openCount)
    }

    @Test
    fun importLanguageAndDiscoverySupportsOfflineSafImports() = runTest {
        val filesDir = tempFolder.newFolder("files")
        val manager = TessdataManager(
            filesDir = filesDir,
            assetOpener = { ByteArrayInputStream(byteArrayOf(9, 8, 7)) },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        manager.ensureLanguagesAvailable("eng")
        val deuPayload = "mock-deu-traineddata".encodeToByteArray()
        val importedFile = manager.importLanguage("deu") { ByteArrayInputStream(deuPayload) }

        assertEquals(File(filesDir, "tessdata/deu.traineddata"), importedFile)
        assertArrayEquals(deuPayload, importedFile.readBytes())

        // Create noise files that should be ignored by discovery.
        File(manager.tessdataDir, "empty.traineddata").writeBytes(ByteArray(0))
        File(manager.tessdataDir, "notes.txt").writeText("ignore me")

        assertEquals(listOf("deu", "eng"), manager.installedLanguages())
        // Multi-language spec works once both languages are present.
        manager.ensureLanguagesAvailable("eng+deu")
    }

    @Test
    fun importLanguageFromUriInfersLanguageNameFromFileUri() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val filesDir = tempFolder.newFolder("files")
        val externalFile = File(tempFolder.root, "fra.traineddata").apply {
            writeBytes("mock-fra-data".encodeToByteArray())
        }
        val manager = TessdataManager(
            filesDir = filesDir,
            assetOpener = { throw FileNotFoundException("unused") },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        val importedLang = manager.importLanguageFromUri(
            contentResolver = context.contentResolver,
            uri = Uri.fromFile(externalFile),
        )

        assertEquals("fra", importedLang)
        assertEquals(listOf("fra"), manager.installedLanguages())
    }

    @Test
    fun rejectsInvalidLanguageCodesAndEmptyStreams() = runTest {
        val filesDir = tempFolder.newFolder("files")
        val manager = TessdataManager(
            filesDir = filesDir,
            assetOpener = { throw FileNotFoundException("missing") },
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
        )

        for (bad in listOf("", " ", "../evil", "eng/deu", ".hidden")) {
            val failed = runCatching {
                manager.importLanguage(bad) { ByteArrayInputStream(byteArrayOf(1)) }
            }.exceptionOrNull()
            assertTrue("Expected IllegalArgumentException for '$bad'", failed is IllegalArgumentException)
        }

        val emptyErr = runCatching {
            manager.importLanguage("spa") { ByteArrayInputStream(ByteArray(0)) }
        }.exceptionOrNull()
        assertTrue("Expected IOException for empty traineddata", emptyErr is IOException)
        assertTrue(
            "Temporary file should be cleaned up on failure",
            manager.tessdataDir.listFiles().orEmpty().isEmpty(),
        )

        val missingErr = runCatching {
            manager.ensureLanguagesAvailable("jpn")
        }.exceptionOrNull()
        assertTrue("Expected FileNotFoundException for missing language", missingErr is FileNotFoundException)
    }
}
