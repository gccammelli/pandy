package io.github.gccammelli.pandy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelSitesTest {
    @Test fun sitesOwnTheirPagesAndFilesOnly() {
        assertTrue(ModelSite.Thingiverse.ownsPage("www.thingiverse.com"))
        assertTrue(ModelSite.Printables.ownsPage("PRINTABLES.com"))
        assertFalse(ModelSite.Printables.ownsPage("printables.com.evil.example"))
        assertFalse(ModelSite.Thingiverse.ownsPage("printables.com"))
        assertFalse(ModelSite.Thingiverse.ownsPage(null))
        assertTrue(ModelSite.Thingiverse.ownsFile("https://cdn.thingiverse.com/assets/a/b/c.stl"))
        assertTrue(ModelSite.Printables.ownsFile("https://files.printables.com/media/prints/1/stls/1.stl?x=1"))
        assertTrue(ModelSite.MakerWorld.ownsFile("https://public-cdn.bblmw.com/a.3mf"))
        for (bad in listOf("http://cdn.thingiverse.com/a.stl", "https://thingiverse.com@evil.example/a.stl", "https://evil.example/thingiverse.com/a.stl",
            "https://cdn.thingiverse.com.evil.example/a.stl", "https://cdn.thingiverse.com\\a.stl", "https://cdn.thingiverse.com/a b.stl", "https://evil.example/?h=cdn.thingiverse.com"))
            assertFalse(ModelSite.Thingiverse.ownsFile(bad), bad)
        assertFalse(ModelSite.Printables.ownsFile("https://cdn.thingiverse.com/a.stl"))
        assertFalse(ModelSite.Thingiverse.ownsFile("https:///a.stl")) // no host
        assertTrue(ModelSite.Thingiverse.ownsFile("https://thingiverse.com:443/a.stl#x"))
    }

    @Test fun othersListsTheOtherSites() {
        assertEquals(listOf(ModelSite.Thingiverse, ModelSite.Printables, ModelSite.Cults3D), ModelSite.MakerWorld.others)
        assertEquals(4, ModelSite.entries.size)
    }

    @Test fun theNewSitesAndTheirSignInLoadInPandy() {
        for (h in listOf("www.thingiverse.com", "cdn.thingiverse.com", "www.printables.com", "account.prusa3d.com", "cults3d.com", "www.cults3d.com")) assertTrue(inAppPage("https", h), h)
        assertFalse(inAppPage("https", "thingiverse.com.evil.example"))
        assertFalse(inAppPage("https", "cults3d.com.evil.example"))
        assertFalse(inAppPage("https", "notcults3d.com"))
    }

    @Test fun cults3dOwnsItsPagesAndFilesAndIsNeverPrinted() {
        assertEquals("https://cults3d.com/en", ModelSite.Cults3D.home)
        assertTrue(ModelSite.Cults3D.ownsPage("cults3d.com"))
        assertFalse(ModelSite.Cults3D.ownsPage("cults3d.com.evil.example"))
        assertTrue(ModelSite.Cults3D.ownsFile("https://downloader.cults3d.com/a/model.zip?x=1"))
        assertFalse(ModelSite.Cults3D.ownsFile("https://notcults3d.com/model.zip"))
        // Its downloads are only saved: no Print button, whatever the printer does.
        for (p in PrinterAvailability.entries) assertFalse(canPrintFromPage(ModelSite.Cults3D, p), p.name)
        assertEquals(listOf(ModelSite.Cults3D), ModelSite.entries.filter { !it.prints })
    }

    @Test fun onlyCults3dAsksWhetherToPrintOrSaveItsOwnFiles() {
        val file = "https://downloader.cults3d.com/a/1"; val ready = PrinterAvailability.Ready
        for (name in listOf("a.stl", "a.3MF", "a.zip", "a.bin", "a", "Vase v1.2", "Vase v1.2.zip", "a.", "rar")) assertTrue(asksToPrint(ModelSite.Cults3D, file, name, ready), name)
        for (name in listOf("a.rar", "a.7z", "a.PNG", "a.obj", "a.stl.apk", "v1.2.pdf")) assertFalse(asksToPrint(ModelSite.Cults3D, file, name, ready), name)
        assertTrue(asksToPrint(ModelSite.Cults3D, file, "a.stl", PrinterAvailability.Unavailable)) // the print sheet says the printer is offline
        assertFalse(asksToPrint(ModelSite.Cults3D, file, "a.stl", PrinterAvailability.None))
        assertFalse(asksToPrint(ModelSite.Cults3D, "https://makerworld.com/a.stl", "a.stl", ready)) // a link that led to another site
        assertFalse(asksToPrint(ModelSite.Cults3D, null, "a.stl", ready))
        for (site in ModelSite.entries - ModelSite.Cults3D) assertFalse(asksToPrint(site, site.home + "/a.stl", "a.stl", ready), site.label)
    }

    @Test fun onlyStlAndThreeMfCanBePrinted() {
        for (n in listOf("a.stl", "A.STL", "b.3mf", "c.stl?token=1")) assertTrue(isPrintableModel(n), n)
        for (n in listOf("a.zip", "a.png", "a.step", "stl")) assertFalse(isPrintableModel(n), n)
    }

    @Test fun siteFileRowsGetPandysOwnPrintButtonAndKeepTheSitesDownloadPlain() {
        assertTrue(SITE_DOWNLOAD_JS.contains("pandy-print-btn")) // the magenta Print button with the bear, beside the site's own buttons
        assertTrue(SITE_DOWNLOAD_JS.contains("window.__pandyPrintUntil = Date.now()")) // it presses the site's Download and says so
        assertTrue(SITE_DOWNLOAD_JS.contains("window.__pandyPrintUntil = Date.now() + 600000")) // long enough to log in, or to choose to download as a guest
        assertTrue(SITE_DOWNLOAD_JS.contains("""if (control.__pandyModel || !answer && (!name || /\bdownload/i.test(name) || MODEL.test(name))) window.__pandyPrintUntil = 0""")) // but another download the user presses ends it, and an icon that doesn't say what it does
        assertTrue(SITE_DOWNLOAD_JS.contains("e.isTrusted")) // only the user: the site presses its own download links, and Print presses Download
        assertTrue(PRINT_INTENT_JS.contains("window.__pandyPrintPage === window.__pandyPage()")) // and so does another model's page
        assertFalse(SITE_DOWNLOAD_JS.contains("nodeValue = want")) // the site's own Download is no longer relabelled to Print
        assertTrue(PRINT_INTENT_JS.contains("__pandyPrintUntil")) // the platform asks the page the same thing when that download arrives
        assertTrue(PRINT_INTENT_JS.contains("__pandyPrintUntil = 0")) // and asking uses the mark up: a cancelled Print does not turn the next plain Download into a print
    }

    @Test fun aDownloadAsksIfPrintWasPressedOnlyWhenItCouldBecomeAPrint() {
        assertTrue(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "a.stl", canPrint = true))
        assertFalse(asksPrintIntent(alreadyPrint = true, fromSite = true, name = "a.stl", canPrint = true)) // MakerWorld's own prints
        assertFalse(asksPrintIntent(alreadyPrint = false, fromSite = false, name = "a.stl", canPrint = true))
        assertFalse(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "a.zip", canPrint = true))
        assertFalse(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "a.stl", canPrint = false))
        // An extensionless signed URL guesses ".bin": asked about only when Print is possible, never for other files
        assertTrue(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "demo.bin", canPrint = true))
        assertTrue(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "DEMO.BIN", canPrint = true))
        assertFalse(asksPrintIntent(alreadyPrint = false, fromSite = true, name = "demo.bin", canPrint = false))
        assertFalse(asksPrintIntent(alreadyPrint = true, fromSite = true, name = "demo.bin", canPrint = true))
        assertFalse(asksPrintIntent(alreadyPrint = false, fromSite = false, name = "demo.bin", canPrint = true))
    }

    @Test fun downloadNamesAreDecodedAndStayPlainFileNames() {
        assertEquals("Calibration Cube.stl", downloadName("Calibration%20Cube.stl"))
        assertEquals("a.stl", downloadName("a.stl;filename*=UTF-8''a.stl"))
        assertEquals("W\u00fcrfel.stl", downloadName("W%C3%BCrfel.stl"))
        assertEquals("100%.stl", downloadName("100%.stl")) // not an escape: kept
        assertEquals("evil.stl", downloadName("..%2F..%2Fevil.stl")) // no folder parts, even encoded
        assertEquals("model", downloadName(""))
    }

    @Test fun downloadNamesCantHideTheirEndingBehindTextDirectionControls() {
        assertEquals("modellts.apk", downloadName("model\u202Elts.apk"))
        assertEquals("modellts.apk", downloadName("model%E2%80%AElts.apk")) // percent-encoded
        for (c in "\u200E\u200F\u061C\u202A\u202B\u202C\u202D\u202E\u2066\u2067\u2068\u2069") assertEquals("a.stl", downloadName("a$c.st${c}l"), c.code.toString(16))
        assertEquals("model", downloadName("\u202E"))
        assertEquals("\u05DE\u05D5\u05D3\u05DC.stl", downloadName("\u05DE\u05D5\u05D3\u05DC.stl")) // right-to-left letters stay
    }

    @Test fun onlyModelsAndArchivesKeepTheirNameWithoutAFileType() {
        for (name in listOf("a.stl", "a.3MF", "a.obj", "a.step", "a.stp", "a.zip", "a.7z", "a.rar")) assertTrue(isModelOrArchive(name), name)
        for (name in listOf("a.apk", "a.html", "a.js", "a.sh", "a.zip.apk", "zip", "")) assertFalse(isModelOrArchive(name), name)
    }

    @Test fun thingiverseAndPrintablesAlwaysOfferPrintWithAPrinterAndMakerWorldNeedsItReady() {
        val none = PrinterAvailability.None; val busy = PrinterAvailability.Unavailable; val ready = PrinterAvailability.Ready
        for (site in listOf(ModelSite.Thingiverse, ModelSite.Printables)) {
            assertTrue(canPrintFromPage(site, ready), site.label)
            assertTrue(canPrintFromPage(site, busy), site.label) // the print sheet says the printer is offline
            assertFalse(canPrintFromPage(site, none), site.label)
        }
        assertTrue(canPrintFromPage(ModelSite.MakerWorld, ready))
        assertFalse(canPrintFromPage(ModelSite.MakerWorld, busy))
        assertFalse(canPrintFromPage(ModelSite.MakerWorld, none))
    }

    @Test fun thePhonePluginSlicesWhenInstalledOrWhenThereIsNoOtherSlicer() {
        assertTrue(usesPhoneSlicer(preferred = true, supported = true, installed = true, hasServer = true))
        assertTrue(usesPhoneSlicer(preferred = true, supported = true, installed = true, hasServer = false))
        assertTrue(usesPhoneSlicer(preferred = true, supported = true, installed = false, hasServer = false)) // the sheet offers to get it
        assertFalse(usesPhoneSlicer(preferred = true, supported = true, installed = false, hasServer = true)) // the add-on slices meanwhile
        assertFalse(usesPhoneSlicer(preferred = false, supported = true, installed = true, hasServer = true))
        assertFalse(usesPhoneSlicer(preferred = false, supported = true, installed = true, hasServer = false))
        assertFalse(usesPhoneSlicer(preferred = true, supported = false, installed = false, hasServer = false)) // iOS
    }
}
