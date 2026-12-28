// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.ModelFile
import io.github.gccammelli.pandy.studio.studio.PlateHelpers
import kotlin.test.*

/** Negative parts, modifiers, support blockers and the like are never read as solid. */
class HelperPartsTest {
    private val cube = meshXml(Shapes.box(20f, 20f, 20f))
    private val small = meshXml(Shapes.box(10f, 10f, 10f))
    private val item = """<item objectid="9"/>"""
    private fun read(model: String, vararg files: Pair<String, String>) = ThreeMf.read(Zip.write((listOf("3D/3dmodel.model" to model) + files).map { it.first to it.second.encodeToByteArray() })).single()
    private fun settings(parts: String) = "Metadata/model_settings.config" to """<config><object id="9">$parts</object></config>"""
    private fun assertCube(o: SceneObject, vararg kinds: PartKind) {
        assertEquals(kinds.toSet(), o.helpers.kinds)
        assertEquals(12, o.mesh.triangleCount); assertEquals(8, o.mesh.vertexCount); assertEquals(20f, o.mesh.bounds().size.z)
    }

    @Test fun everyKindOfHelperPartIsLeftOutAndNamed() {
        for ((type, kind) in mapOf("negative_part" to PartKind.Negative, "modifier_part" to PartKind.Modifier, "support_blocker" to PartKind.SupportBlocker,
            "support_enforcer" to PartKind.SupportEnforcer, "precise_seam_center" to PartKind.Seam, "something_new" to PartKind.Unknown))
            assertCube(ThreeMf.read(helperProject(type)).single(), kind)
        assertCube(ThreeMf.read(helperProject("modifier_part", "negative_part", "modifier_part")).single(), PartKind.Negative, PartKind.Modifier)
    }

    @Test fun solidPartsStayOneObject() {
        for (type in listOf("normal_part", "")) ThreeMf.read(helperProject(type)).single().let { o ->
            assertTrue(o.helpers.isEmpty); assertEquals(24, o.mesh.triangleCount); assertEquals(25f, o.mesh.bounds().size.z)
        }
    }

    @Test fun olderFilesHaveTheTypeInThePartsMetadata() {
        val model = modelXml("""<object id="1">$cube</object><object id="2">$small</object><object id="9"><components><component objectid="1"/><component objectid="2"/></components></object>""", item)
        for (key in listOf("part_type", "volume_type"))
            assertCube(read(model, settings("""<part id="1"/><part id="2" subtype="normal_part"><metadata key="$key" value="modifier_part"/></part>""")), PartKind.Modifier)
    }

    /** Two model files can each have a part 1: the slicers tell them apart by their place in the list. */
    @Test fun partsWithTheSameIdAreToldApartByTheirPlace() {
        val model = modelXml("""<object id="9"><components><component p:path="/3D/Objects/a.model" objectid="1"/><component p:path="/3D/Objects/b.model" objectid="1"/></components></object>""", item)
        val files = arrayOf("3D/Objects/a.model" to modelXml("""<object id="1">$cube</object>""", ""), "3D/Objects/b.model" to modelXml("""<object id="1">$small</object>""", ""))
        assertCube(read(model, *files, settings("""<part id="1" subtype="normal_part"/><part id="1" subtype="negative_part"/>""")), PartKind.Negative)
        val other = read(model, *files, settings("""<part id="1" subtype="support_blocker"/><part id="1" subtype="normal_part"/>"""))
        assertEquals(10f, other.mesh.bounds().size.z); assertEquals(setOf(PartKind.SupportBlocker), other.helpers.kinds)
    }

    /** The slicers list the parts of components of components level by level, without empty ones. */
    @Test fun nestedAndEmptyComponentsKeepTheirPlace() {
        val model = modelXml("""<object id="1">$cube</object><object id="2">$small</object><object id="3"><mesh><vertices/><triangles/></mesh></object>
            <object id="4"><components><component objectid="1"/></components></object>
            <object id="9"><components><component objectid="3"/><component objectid="4"/><component objectid="1"/><component objectid="2"/></components></object>""", item)
        // 1 and 2 are one level down, the 1 inside 4 is two: that last one is the modifier.
        val o = read(model, settings("""<part id="1" subtype="normal_part"/><part id="2" subtype="support_enforcer"/><part id="1" subtype="modifier_part"/>"""))
        assertCube(o, PartKind.SupportEnforcer, PartKind.Modifier)
    }

    /** PrusaSlicer keeps all parts in one mesh and names the triangles of each. */
    @Test fun prusaSlicersHelperPartsAreTrianglesOfTheMesh() {
        val both = Shapes.box(20f, 20f, 20f).merged(Mesh(Shapes.box(10f, 10f, 10f).positions.map { it + 30f }.toFloatArray(), Shapes.box(10f, 10f, 10f).indices))
        val model = modelXml("""<object id="9">${meshXml(both)}</object>""", item)
        fun config(helper: String) = "Metadata/Slic3r_PE_model.config" to """<config><object id="9"><metadata type="object" key="name" value="a"/>
            <volume firstid="0" lastid="11"><metadata type="volume" key="volume_type" value="ModelPart"/></volume><volume firstid="12" lastid="23">$helper</volume></object></config>"""
        for ((type, kind) in mapOf("NegativeVolume" to PartKind.Negative, "ParameterModifier" to PartKind.Modifier, "SupportBlocker" to PartKind.SupportBlocker, "SupportEnforcer" to PartKind.SupportEnforcer)) {
            val o = read(model, config("""<metadata type="volume" key="volume_type" value="$type"/>"""))
            assertCube(o, kind); assertFalse(o.helpers.workInPrint)
        }
        assertCube(read(model, config("""<metadata type="volume" key="modifier" value="1"/>""")), PartKind.Modifier)
        read(model, config("""<metadata type="volume" key="volume_type" value="ModelPart"/>""")).let { assertTrue(it.helpers.isEmpty); assertEquals(24, it.mesh.triangleCount) }
        val broken = "Metadata/Slic3r_PE_model.config" to """<config><object id="9"><volume><metadata key="volume_type" value="NegativeVolume"/></volume></object></config>"""
        assertFailsWith<IllegalArgumentException> { read(model, broken) } // never solid for want of knowing which they are
    }

    @Test fun onlyWhatKeepsItsShapeOpensAndOnlyWhatBambuStudioKnowsPrints() {
        fun of(vararg k: PartKind) = HelperParts(k.toSet())
        assertTrue(of(PartKind.Modifier, PartKind.SupportBlocker, PartKind.SupportEnforcer, PartKind.Seam).canBeLeftOut)
        assertFalse(of(PartKind.Modifier, PartKind.Negative).canBeLeftOut); assertFalse(of(PartKind.Unknown).canBeLeftOut)
        assertTrue(of(PartKind.Negative, PartKind.Modifier, PartKind.SupportBlocker, PartKind.SupportEnforcer).workInPrint)
        assertFalse(of(PartKind.Modifier, PartKind.Seam).workInPrint); assertFalse(of(PartKind.Unknown).workInPrint)
        assertEquals("negative parts", of(PartKind.Negative).toString())
        assertEquals("negative parts, modifiers and support blockers", of(PartKind.SupportBlocker, PartKind.Modifier, PartKind.Negative).toString())
    }

    /** What the print sheet goes by, for the plate that is to be printed. */
    @Test fun aPlateHasTheHelperPartsOfItsOwnObjects() {
        fun plate(id: Int, vararg objects: Int) = """<plate><metadata key="plater_id" value="$id"/>""" +
            objects.joinToString("") { """<model_instance><metadata key="object_id" value="$it"/><metadata key="instance_id" value="0"/></model_instance>""" } + "</plate>"
        fun helpers(vararg files: Pair<String, String>) = PlateHelpers.read(Zip.write(files.map { it.first to it.second.encodeToByteArray() }))
        val objects = """<object id="1"><part id="1" subtype="normal_part"/></object><object id="2"><part id="1" subtype="precise_seam_center"/><part id="2" subtype="negative_part"/></object>"""
        fun project(plates: String) = helpers("Metadata/model_settings.config" to "<config>$objects$plates</config>")
        val seam = HelperParts(setOf(PartKind.Seam, PartKind.Negative))
        project(plate(1, 1) + plate(2, 2)).let { assertEquals(HelperParts.NONE, it.on(1)); assertEquals(seam, it.on(2)); assertEquals(seam, it.on(3)) }
        assertEquals(seam, project("").on(1)) // no plates: every object
        project(plate(1, 1) + plate(2)).let { assertEquals(seam, it.on(1)); assertEquals(seam, it.on(2)) } // an object on no plate can stand on any
        assertEquals("seam parts", seam.solidInPrint.toString()) // the negative parts would work
        val prusa = helpers("Metadata/Slic3r_PE_model.config" to """<config><object id="1"><volume firstid="0" lastid="11"/><volume firstid="12" lastid="23"><metadata key="volume_type" value="NegativeVolume"/></volume></object></config>""").on(1)
        assertEquals(HelperParts(setOf(PartKind.Negative), foreign = true), prusa); assertEquals(prusa, prusa.solidInPrint)
        assertEquals(HelperParts.NONE, helpers("3D/3dmodel.model" to modelXml("", "")).on(1))
    }

    @Test fun aFileSaysWhichHelperPartsItsPlatesHave() {
        val file = assertIs<ModelFile.Project>(ModelFile.read("bracket.3mf", helperProject("modifier_part", "support_blocker")))
        assertEquals(setOf(PartKind.Modifier, PartKind.SupportBlocker), file.helpers.kinds)
        assertEquals(20f, file.plates.single().models.single().mesh.bounds().size.z)
        // On no plate: not opened, so nothing to ask about.
        val files = Zip.read(helperProject("negative_part"))
        val model = files.getValue("3D/3dmodel.model").decodeToString().replace("</resources>", """<object id="10">$cube</object></resources>""").replace("</build>", """<item objectid="10"/></build>""")
        val config = files.getValue("Metadata/model_settings.config").decodeToString().replace("""key="object_id" value="9"""", """key="object_id" value="10"""")
        val other = assertIs<ModelFile.Project>(ModelFile.read("bracket.3mf", Zip.write((files + mapOf("3D/3dmodel.model" to model.encodeToByteArray(), "Metadata/model_settings.config" to config.encodeToByteArray())).toList())))
        assertTrue(other.helpers.isEmpty); assertEquals(1, other.plates.single().models.size)
    }
}
