// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.slicer

import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.io.helperProject
import io.github.gccammelli.pandy.studio.io.meshXml
import io.github.gccammelli.pandy.studio.io.modelXml
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.ModelFile
import io.github.gccammelli.pandy.studio.studio.PlateHelpers
import io.github.gccammelli.pandy.studio.studio.SliceState
import io.github.gccammelli.pandy.studio.studio.Studio
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * Parts that aren't solid, through the real slicers (the variables: [EngineWarningTest]). Studio's plate never prints
 * them, and the original project, which the print sheet slices, uses them for what they are.
 */
class BambuEngineHelperPartsTest : EngineHelperPartsTest("bambu", "PANDY_BAMBU")
class OrcaEngineHelperPartsTest : EngineHelperPartsTest("orca", "PANDY_ORCA")

abstract class EngineHelperPartsTest(private val engineId: String, private val env: String) {
    private val executor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())
    private lateinit var host: EngineDesktop
    private lateinit var studio: Studio

    @BeforeTest fun start() = runBlocking(scope.coroutineContext) {
        val cli = System.getenv("${env}_CLI")?.let(::File); val resources = System.getenv("${env}_RESOURCES")?.let(::File)
        assumeTrue("the $engineId command line and resources are set", cli != null || resources != null)
        // Set but wrong is a mistake, not a reason to skip an engine in silence.
        assertTrue(cli?.canExecute() == true, "${env}_CLI is an executable file")
        assertTrue(resources?.isDirectory == true, "${env}_RESOURCES is a folder")
        host = EngineDesktop(engineId, cli, resources)
        studio = Studio(host, scope).also { host.studio = it }
        studio.load("Bambu Lab X1 Carbon 0.4 nozzle").join()
        assertNull(studio.loadError, studio.loadError)
    }

    @AfterTest fun stop() { executor.shutdown() }

    /** What was sliced: how high it is, and how much filament it takes. */
    private class Print(val height: Double, val filament: Double)

    private fun print(sliced: ByteArray?): Print {
        val gcode = Zip.read(assertNotNull(sliced, "sliced")).getValue("Metadata/plate_1.gcode").decodeToString()
        fun header(name: String) = Regex("""^; $name\s*[:=]\s*([\d.]+)""", RegexOption.MULTILINE).find(gcode)?.groupValues?.get(1)?.toDouble() ?: fail("no $name")
        return Print(header("max_z_height"), header("(?:total filament length|filament used) \\[mm\\]"))
    }

    /** The project opened in Studio without its helper parts, and sliced there. */
    private fun studioPrint(vararg types: String): Print = runBlocking(scope.coroutineContext) {
        studio.addFile(ModelFile.read("bracket.3mf", helperProject(*types)), 1, replace = true, withoutHelpers = true)
        studio.slice()
        kotlinx.coroutines.withTimeout(6 * 60_000L) { while (studio.state is SliceState.Running) kotlinx.coroutines.delay(50) }
        print((studio.state as? SliceState.Done ?: fail("slice: ${studio.state}")).run.sliced)
    }

    /** The project itself, as the print sheet slices it. */
    private fun projectPrint(vararg types: String): Print = projectPrint(helperProject(*types))

    private fun projectPrint(project: ByteArray): Print = runBlocking(scope.coroutineContext) {
        studio.addFile(ModelFile.read("bracket.3mf", helperProject()), 1, replace = true)
        val run = host.run(studio.job()!!.copy(model3mf = project))
        assertNotNull(run.sliced, run.log.takeLast(5).joinToString("\n"))
        print(run.sliced)
    }

    @Test fun studioPrintsTheSolidPartsAlone() {
        val cube = studioPrint()
        assertEquals(20.0, cube.height, 0.01)
        val opened = studioPrint("modifier_part", "support_blocker", "support_enforcer")
        assertEquals(cube.height, opened.height, 0.01)
        // Bambu Studio varies by a tenth of a millimetre from run to run; a part printed as solid adds about 100.
        assertEquals(cube.filament, opened.filament, 1.0)
    }

    @Test fun theProjectItselfPrintsWithItsParts() {
        val cube = projectPrint()
        assertEquals(20.0, cube.height, 0.01)
        assertEquals(25.0, projectPrint("normal_part").height, 0.01)
        val cut = projectPrint("negative_part")
        assertEquals(20.0, cut.height, 0.01); assertNotEquals(cube.filament, cut.filament, 1.0, "the negative part cuts into the cube")
        assertEquals(20.0, projectPrint("modifier_part", "support_blocker", "support_enforcer").height, 0.01)
    }

    /** Why the print sheet refuses such a project: neither command line reads PrusaSlicer's part types. */
    @Test fun prusaSlicersHelperPartsPrintAsSolid() {
        val small = Shapes.box(10f, 10f, 10f)
        val both = Shapes.box(20f, 20f, 20f).merged(Mesh(FloatArray(small.positions.size) { small.positions[it] + if (it % 3 == 2) 15f else 5f }, small.indices))
        val model = modelXml("""<object id="1" type="model">${meshXml(both)}</object>""", """<item objectid="1" transform="1 0 0 0 1 0 0 0 1 118 118 0" printable="1"/>""")
        val config = """<config><object id="1"><volume firstid="0" lastid="11"/><volume firstid="12" lastid="23"><metadata type="volume" key="volume_type" value="ParameterModifier"/></volume></object></config>"""
        val files = Zip.read(helperProject()) - "Metadata/model_settings.config" + mapOf("3D/3dmodel.model" to model.encodeToByteArray(), "Metadata/Slic3r_PE_model.config" to config.encodeToByteArray())
        val project = Zip.write(files.toList())
        assertFalse(PlateHelpers.read(project).on(1).workInPrint)
        assertEquals(25.0, projectPrint(project).height, 0.01)
    }

    /** Why a project with copies that Bambu Studio didn't write is refused there too: the second copy's modifier is solid. */
    @Test fun copiesLoseTheirPartsInOtherFiles() {
        val project = Zip.write(Zip.read(helperProject("modifier_part")).mapValues { (name, bytes) ->
            if (name != "3D/3dmodel.model") bytes else bytes.decodeToString()
                .replace("</build>", """<item objectid="9" transform="1 0 0 0 1 0 0 0 1 60 60 0" printable="1"/></build>""").encodeToByteArray()
        }.toList())
        assertFalse(ModelFile.read("bracket.3mf", project).helpers.workInPrint); assertFalse(PlateHelpers.read(project).on(1).workInPrint)
        assertEquals(25.0, projectPrint(project).height, 0.01)
    }

    /** Why the print sheet, which always slices with Bambu Studio, refuses such a project. */
    @Test fun onlyOrcaSlicerKnowsSeamParts() {
        assertEquals(if (engineId == "orca") 20.0 else 25.0, projectPrint("precise_seam_center").height, 0.01)
    }
}
