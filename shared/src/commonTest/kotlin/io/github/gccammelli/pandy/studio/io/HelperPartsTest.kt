// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.studio.ModelFile
import io.github.gccammelli.pandy.studio.studio.PlateHelpers
import io.github.gccammelli.pandy.studio.studio.projectPlates
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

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

    /** As the slicers do: such a file would otherwise print its supports as solid. */
    @Test fun aFileThatUsesAnObjectWhichIsNoModelIsRefused() {
        fun build(type: String) = modelXml("""<object id="9" type="$type">$cube</object>""", item)
        fun component(type: String) = modelXml("""<object id="1">$cube</object><object id="2" type="$type">$small</object><object id="9"><components><component objectid="1"/><component objectid="2"/></components></object>""", item)
        val project = settings("""<part id="1" subtype="normal_part"/><part id="2" subtype="normal_part"/>""")
        for (type in listOf("support", "solidsupport", "surface")) for (model in listOf(build(type), component(type))) {
            assertTrue(type in assertFailsWith<IllegalArgumentException> { read(model) }.message!!)
            assertFailsWith<IllegalArgumentException> { read(model, project) }
        }
        for (type in listOf("model", "other", "")) { read(build(type)); assertEquals(24, read(component(type), project).mesh.triangleCount) }
        // One that nothing uses does no harm.
        read(modelXml("""<object id="1" type="support">$small</object><object id="9">$cube</object>""", item)).let { assertEquals(12, it.mesh.triangleCount) }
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

    private val two = modelXml("""<object id="1">$cube</object><object id="2">$small</object><object id="9"><components><component objectid="1"/><component objectid="2"/></components></object>""", item)
    private val modifier = """<part id="1" subtype="normal_part"/><part id="2" subtype="modifier_part"/>"""

    /** Odd forms of the part settings that Bambu Studio and OrcaSlicer still take. */
    @Test fun theSettingsAreReadAsTheSlicersReadThem() {
        val file = "Metadata/model_settings.config"
        fun config(text: String, name: String = file) = assertCube(read(two, name to text), PartKind.Modifier)
        config("""<config><object id="9">${modifier.replace("<part", "<volume")}</object></config>""")
        config("""<config><object id="9">$modifier</object></config>""", "Metadata\\Model_Settings.config")
        config("""<config><more><object id="9"><parts>$modifier</parts></object></more></config>""")
        for (id in listOf("09", "+9", "9.0", "9\n")) config("""<config><object id="$id">$modifier</object></config>""")
        for (id in listOf("02", "2x")) config("""<config><object id="9">${modifier.replace("\"2\"", "\"$id\"")}</object></config>""")
    }

    /** Never solid for want of knowing what is. */
    @Test fun aProjectWhosePartsAreUnclearIsRefused() {
        val config = """<config><object id="9">$modifier</object></config>"""; val file = "Metadata/model_settings.config"
        fun refused(model: String, vararg files: Pair<String, String>) { assertFailsWith<IllegalArgumentException> { read(model, *files) } }
        refused(two, file to "<config/>", "Metadata/Model_settings.config" to config) // which one counts?
        refused(two, file to config.map { "$it\u0000" }.joinToString("")) // UTF-16
        for (broken in listOf(config.dropLast(12), config.dropLast(1), "<!DOCTYPE config [<!ENTITY m \"modifier_part\">]>$config", config.replace("</object>", "</part>"), "$config</config>", "modifier_part")) refused(two, file to broken)
        refused(two, file to config.replace("\"9\"", "\"8\"")) // no such object
        refused(two, file to config.replace("\"2\"", "\"3\"")) // no such part
        refused(two, file to config.replace("\"9\"", "\"2\"").replace("part id=\"2\"", "part id=\"1\"")) // a part's own settings
        refused(two, file to config.replace("<part id=\"2\"", "<part id=\"2\" lastid=\"5\""))
        refused(two, file to "<config><object id=\"9\">$modifier</object><object id=\"9\">$modifier</object></config>")
        for (id in listOf(" 9", "")) refused(two, file to config.replace("\"9\"", "\"$id\"")) // 0 to the slicers
        for (id in listOf(" 2", "")) refused(two, file to config.replace("\"2\"", "\"$id\""))
        for (place in listOf("./Metadata/", "/Metadata/", "")) refused(two, place + "model_settings.config" to config) // the slicers don't look there
        refused(two, file to " ".repeat(5_000_000) + "<config/>")
        Zip.open(Zip.write(listOf(file to ByteArray(5_000)))).let { assertEquals(5_000L, it.size(file)); assertNull(it.size("other")) }
        read(two, file to " ").let { assertEquals(24, it.mesh.triangleCount) }
    }

    /** Each of these small files once kept the reader busy for a minute or more, where no time limit could stop it. */
    @Test fun filesMadeToTakeForeverAreSoonDone() {
        val many = 200_000; val file = "Metadata/model_settings.config"; val config = """<config><object id="9">$modifier</object></config>"""
        val start = TimeSource.Monotonic.markNow()
        for (tag in listOf("<metadata name ", "<item ", "<item objectid ")) assertTrue(ThreeMf.splitCopies(("<model>" + tag.repeat(many)).encodeToByteArray()).isEmpty())
        for ((open, close) in listOf("<object id=\"9\">" to "</object>", "<part id=\"2\" subtype=\"modifier_part\">" to "</part>"))
            assertFailsWith<IllegalArgumentException> { read(two, file to "<config>" + open.repeat(many) + close.repeat(many) + "</config>") }
        val archive = Zip.open(Zip.write(listOf(file to (config + "<!--" + "<plate><model_instance>".repeat(many / 2) + "-->").encodeToByteArray())))
        assertNull(projectPlates(archive))
        assertTrue(start.elapsedNow() < 30.seconds, "${start.elapsedNow()}")
    }

    /** The slicers ignore the mesh of an object that has components. */
    @Test fun anObjectsOwnMeshGivesWayToItsComponents() {
        val both = modelXml("""<object id="1">$small</object><object id="9">$cube<components><component objectid="1"/></components></object>""", item)
        assertEquals(10f, read(both).mesh.bounds().size.z)
        read(both, settings("""<part id="1" subtype="modifier_part"/>""")).let { assertEquals(0, it.mesh.triangleCount); assertEquals(setOf(PartKind.Modifier), it.helpers.kinds) }
    }

    /** Bambu Studio forgets the types for all copies but the first, unless it wrote the file. */
    @Test fun copiesOnlyPrintWithTheirPartsFromBambuStudiosOwnFiles() {
        fun helpers(items: Int, application: String? = null, id: String = "9") = ThreeMf.read(Zip.write(listOf("3D/3dmodel.model" to
            two.replace(item, item + """<item transform="1 0 0 0 1 0 0 0 1 50 0 0" objectid='$id' />""".repeat(items - 1))
                .replace("<resources>", (application?.let { """<metadata name="Application">$it</metadata>""" } ?: "") + "<resources>"), settings(modifier)).map { it.first to it.second.encodeToByteArray() })).map { it.helpers }
        assertTrue(helpers(1).single().workInPrint)
        assertTrue(helpers(2, "BambuStudio-02.09.02.65").all { it.workInPrint })
        // None of them is hidden by what looks like another build or a value, or by another way to write an id.
        fun copies(build: String, head: String = "") = ThreeMf.splitCopies("""<model>$head<resources/>$build</model>""".encodeToByteArray())
        val twice = "<build>$item$item</build>"
        for (build in listOf("$twice<!--<build><item objectid='8'/>-->", "$twice<![CDATA[<build>]]>", "$twice<build/>", "<!-- objectid=' -->$twice", "<build>$item<item objectid='&#57;'/></build>", "<build>$item<item\nobjectid = '&#x39;'/></build>"))
            assertEquals(setOf("9"), copies(build), build)
        // A file can end anywhere, and not everything that looks like an id has a value.
        val cut = "<model objectid = '9' objectid = '9'"
        for (end in cut.indices) assertEquals(if (end < cut.length - 1) emptySet() else setOf("9"), ThreeMf.splitCopies(cut.take(end).encodeToByteArray()), cut.take(end))
        assertTrue(copies("<item objectid/><item objectid=9 objectid=9/><item object='9' object='9'/><item myobjectid='9' myobjectid='9'/>").isEmpty())
        // Zeros in front change nothing about an id, but one cut short would read as another. The longest one that is read
        // whole still counts; a longer one could be any object's.
        assertEquals(setOf("9"), copies("<build>$item<item objectid='${"9".padStart(40, '0')}'/></build>"))
        for (long in listOf("9".padStart(41, '0'), "9".padStart(47, '0'), "&#48;".repeat(9) + "9")) {
            assertContains(assertFailsWith<IllegalArgumentException>(long) { copies("<build>$item<item objectid='$long'/></build>") }.message!!, "isn't clear which")
            assertFailsWith<IllegalArgumentException>(long) { helpers(2, id = long) }
        }
        val own = """<metadata name="Application">BambuStudio-02.09.02.65</metadata>"""
        assertTrue(copies(twice, own).isEmpty())
        assertEquals(setOf("9"), copies(twice, """<metadata note=' name="Application"' name="Title">BambuStudio-</metadata>"""))
        for (head in listOf("<!--$own-->", own + own.replace("Bambu", "Other"), "<![CDATA[$own]]>", "<?x $own?>")) assertEquals(setOf("9"), copies(twice, head), head)
        // The declaration that every slicer writes is no such thing.
        fun declared(before: String) = ThreeMf.splitCopies("""$before<model>$own<resources/>$twice</model>""".encodeToByteArray())
        for (before in listOf("""<?xml version="1.0" encoding="UTF-8"?>""", "\uFEFF<?xml version=\"1.0\"?>")) assertTrue(declared(before).isEmpty(), before)
        assertEquals(setOf("9"), ThreeMf.splitCopies("""<?x $own?><model><resources/>$twice</model>""".encodeToByteArray()))
        for (h in listOf(helpers(2), helpers(3, "OrcaSlicer-2.5.5"), helpers(2, id = "09"))) for (o in h) { assertFalse(o.workInPrint); assertTrue(o.canBeLeftOut) }
    }

    /** PrusaSlicer's names mean nothing to Bambu Studio in its own settings. */
    @Test fun prusaSlicersNamesDontWorkInPrint() {
        for (type in listOf("ParameterModifier", "NegativeVolume", "SupportBlocker", "SupportEnforcer")) ThreeMf.read(helperProject(type)).single().helpers.let { assertFalse(it.isEmpty); assertFalse(it.workInPrint) }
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
        fun volumes(vararg v: String) = "Metadata/Slic3r_PE_model.config" to """<config><object id="9">${v.joinToString("")}</object></config>"""
        fun solid(attrs: String) = """<volume $attrs><metadata key="volume_type" value="ModelPart"/></volume>"""
        fun helper(attrs: String) = """<volume $attrs><metadata key="volume_type" value="ParameterModifier"/></volume>"""
        val body = solid("firstid=\"0\" lastid=\"11\"")
        // Never solid for want of knowing which they are, and never without a solid part's triangles.
        for (odd in listOf("", "firstid=\"12\"", "firstid=\"23\" lastid=\"12\"", "firstid=\"12\" lastid=\"24\"", "firstid=\"-1\" lastid=\"3\"", "firstid=\"11\" lastid=\"23\""))
            assertFailsWith<IllegalArgumentException>(odd) { read(model, volumes(body, helper(odd))) }
        // Triangles in no part, which PrusaSlicer drops: between two, at the start and at the end.
        for ((first, second) in listOf("0" to "11" to ("18" to "23"), "1" to "11" to ("12" to "23"), "0" to "11" to ("12" to "22")))
            assertFailsWith<IllegalArgumentException>("$first $second") { read(model, volumes(solid("firstid=\"${first.first}\" lastid=\"${first.second}\""), helper("firstid=\"${second.first}\" lastid=\"${second.second}\""))) }
        assertCube(read(model, volumes(body, helper("firstid=\"12\" lastid=\"23\""))), PartKind.Modifier)
        assertCube(read(model, volumes(helper("firstid=\"18\" lastid=\"23\""), body, helper("firstid=\"12\" lastid=\"17\""))), PartKind.Modifier)
        assertCube(read(model, config("""<metadata key="volume_type" value="ParameterModifier"/>""").let { (f, c) -> f to c.replace("object id=\"9\"", "object id=\"09\"") }), PartKind.Modifier)
        // The same object twice: which one counts?
        assertFailsWith<IllegalArgumentException> { read(model, volumes(body, helper("firstid=\"12\" lastid=\"23\"")).let { (f, c) -> f to c.replace("<config>", "<config>" + c.substringAfter("<config>").substringBefore("</config>")) }) }
        // Both kinds of settings for one object: each may name a helper part.
        val prusa = volumes(body, helper("firstid=\"12\" lastid=\"23\""))
        assertCube(read(model, prusa, settings("""<part id="9" subtype="normal_part"/>""")), PartKind.Modifier)
        assertFailsWith<IllegalArgumentException> { read(model, prusa, settings("""<part id="9" subtype="normal_part"/><part id="5" subtype="modifier_part"/>""")) }
        val inside = modelXml("""<object id="9">${meshXml(both)}</object><object id="10"><components><component objectid="9"/></components></object>""", """<item objectid="10"/>""")
        assertFailsWith<IllegalArgumentException> { read(inside, volumes(body, helper("firstid=\"12\" lastid=\"23\""))) }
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
        fun helpers(vararg files: Pair<String, String>, model: String = modelXml("", """<item objectid="1"/><item objectid="2"/>""")) = PlateHelpers.read(Zip.write((files.toList() + ("3D/3dmodel.model" to model)).map { it.first to it.second.encodeToByteArray() }))
        val objects = """<object id="1"><part id="1" subtype="normal_part"/></object><object id="2"><part id="1" subtype="precise_seam_center"/><part id="2" subtype="negative_part"/></object>"""
        fun project(plates: String) = helpers("Metadata/model_settings.config" to "<config>$objects$plates</config>")
        val seam = HelperParts(setOf(PartKind.Seam, PartKind.Negative))
        project(plate(1, 1) + plate(2, 2)).let { assertEquals(HelperParts.NONE, it.on(1)); assertEquals(seam, it.on(2)); assertEquals(seam, it.on(3)); assertEquals(seam, it.all) }
        assertEquals(seam, project("").on(1)) // no plates: every object
        // However a plate is written, and one that can't be read for sure could hold any object.
        fun holds(plates: String) = project(plates + plate(2, 1)).on(1)
        assertEquals(seam, holds(plate(1, 2).replace('"', '\'')))
        assertEquals(seam, holds(plate(1, 2).replace("""key="object_id" value="2"""", """value="2" key="object_id"""")))
        for (bad in listOf(plate(1).replace("</plate>", """<model_instance><metadata key="object_id" value=" 2"/></model_instance></plate>"""),
            plate(1).replace("</plate>", "<model_instance/></plate>"), plate(1, 1).replace("""value="1"/><model""", """value=" 1"/><model"""), plate(1, 1) + plate(1, 2),
            plate(1, 1).replace("value=\"1\"/><metadata key=\"instance", "value=\"4294967297\"/><metadata key=\"instance"),
            plate(1, 1).replace("value=\"1\"/><metadata key=\"instance", "value=\"0000000000001\"/><metadata key=\"instance")))
            assertEquals(seam, holds(bad), bad)
        assertEquals(seam, project(plate(0, 1) + plate(1, 1) + plate(2, 2)).on(0))
        project(plate(1, 1) + plate(2)).let { assertEquals(seam, it.on(1)); assertEquals(seam, it.on(2)) } // an object on no plate can stand on any
        assertEquals("seam parts", seam.solidInPrint.toString()) // the negative parts would work
        val prusa = helpers("Metadata/Slic3r_PE_model.config" to """<config><object id="1"><volume firstid="0" lastid="11"/><volume firstid="12" lastid="23"><metadata key="volume_type" value="NegativeVolume"/></volume></object></config>""").on(1)
        assertEquals(HelperParts(setOf(PartKind.Negative), lostInPrint = setOf(PartKind.Negative)), prusa); assertEquals("negative parts", prusa.solidInPrint.toString())
        assertEquals(HelperParts.NONE, helpers().on(1))
        // Copies that Bambu Studio would take for solid, on the plate that has the object.
        val copies = helpers("Metadata/model_settings.config" to "<config>${objects.replace("precise_seam_center", "modifier_part")}${plate(1, 1)}${plate(2, 2)}</config>", model = modelXml("", """<item objectid="2"/><item objectid="2"/>"""))
        assertTrue(copies.on(1).workInPrint); assertEquals("negative parts and modifiers", copies.on(2).solidInPrint.toString())
        // Only those that would print as solid are named.
        val mixed = helpers(settings("""<part id="1" subtype="ParameterModifier"/><part id="2" subtype="support_blocker"/>"""), model = modelXml("", item)).on(1)
        assertEquals("modifiers and support blockers", mixed.toString()); assertEquals("modifiers", mixed.solidInPrint.toString())
        // Nothing of an object that isn't in the file is printed.
        assertTrue(helpers(settings("""<part id="1" subtype="precise_seam_center"/>""")).on(1).workInPrint)
        // Ids that the slicers read as 0: the types get lost, on whichever plate that is.
        val modifier = settings(modifier + plate(1, 9)); val model = modelXml("", item)
        assertTrue(helpers(modifier, model = model).on(1).workInPrint)
        for ((from, to) in listOf("object id=\"9\"" to "object id=\" 9\"", "object id=\"9\"" to "object", "part id=\"2\"" to "part id=\" 2\"", "part id=\"2\"" to "part"))
            assertEquals("modifiers", helpers(modifier.first to modifier.second.replace(from, to), model = model).on(1).solidInPrint.toString(), to)
        assertEquals("modifiers", helpers(modifier, model = modelXml("", """<item objectid=" 9"/>""")).on(2).solidInPrint.toString())
        // Files made to hide that the object is printed, and one that names another root model.
        val seamed = settings("""<part id="1" subtype="precise_seam_center"/>""")
        for (odd in listOf("$model<!--<build><item objectid=\"8\"/>-->", modelXml("", "<item objectid=\"&#57;\"/>"), modelXml("""<object id="10"><components><component objectid="9"/></components></object>""", """<item objectid="10"/>"""),
            modelXml("""<object id="9"/>""", """<item objectid="10"/>"""), "<!DOCTYPE model [<!ENTITY nine \"9\">]>" + modelXml("", "<item objectid=\"&nine;\"/>"), modelXml("", "<item objectid=\"4294967305\"/>"), "\u0000<" + model.map { "\u0000$it" }.joinToString("")))
            assertEquals("seam parts", helpers(seamed, model = odd).on(1).solidInPrint.toString(), odd)
        fun rels(target: String) = "_rels/.rels" to """<Relationships><Relationship Target="/a.png" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/thumbnail"/><Other Target="/3D/3dmodel.model" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/><Relationship Target="/3D/3dmodel.model" Type="3dmodel"/><Relationship Target="$target" Type="http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel"/></Relationships>"""
        assertFalse(helpers(seamed, rels("/3D/3dmodel.model"), model = model).on(1).workInPrint)
        assertFalse(helpers(seamed, rels("/3d/3DModel.model"), model = model).on(1).workInPrint) // the slicers find that one
        assertTrue(helpers(seamed, rels("/3D/3dmodel.model")).on(1).workInPrint)
        assertFailsWith<IllegalArgumentException> { helpers(seamed, rels("/3D/other.model"), "3D/other.model" to model) }
        for (other in listOf("3d/3DModel.model", "3D\\3dmodel.model")) assertContains(assertFailsWith<IllegalArgumentException>(other) { helpers(seamed, other to model) }.message!!, "which model")
        assertContains(assertFailsWith<IllegalArgumentException> { helpers(seamed, "_rels/.rels" to "<Relationships>", model = model) }.message!!, "_rels/.rels can't be read")
        // Without its usual name the root model is only known for sure when it is named.
        fun elsewhere(model: String, vararg files: Pair<String, String>) = PlateHelpers.read(Zip.write((files.toList() + listOf(seamed, "3D/other.model" to model)).map { it.first to it.second.encodeToByteArray() })).on(1).workInPrint
        val others = modelXml("", """<item objectid="1"/>""")
        assertFalse(elsewhere(model)); assertFalse(elsewhere(others)); assertTrue(elsewhere(others, rels("/3D/other.model").let { (f, r) -> f to r.replace("/3D/3dmodel.model", "/3D/other.model") }))
        // A mark for UTF-8 at the start changes nothing; and all kinds count when the ids of several objects aren't clear.
        assertTrue(helpers(modifier, model = "\uFEFF$model").on(1).workInPrint)
        assertEquals("negative parts and seam parts", helpers("Metadata/model_settings.config" to "<config>${objects.replace("object id=\"1\"", "object id=\"3\"").replace("normal_part", "negative_part")}</config>", model = modelXml("", """<item objectid=" 9"/>""")).on(1).solidInPrint.toString())
    }

    @Test fun aMeshLosesManyRangesOfTrianglesInAnyOrder() {
        val mesh = Mesh(FloatArray(9), IntArray(300_000) { it % 3 }) // 100,000 triangles
        assertEquals(50_000, mesh.without((0 until 50_000).map { it * 2..it * 2 }.reversed()).triangleCount)
        assertEquals(99_990, mesh.without(listOf(5..9, 0..6, 2..3)).triangleCount)
        assertEquals(0, mesh.without(listOf(0..Int.MAX_VALUE)).triangleCount)
    }

    @Test fun aFileSaysWhichHelperPartsItsPlatesHave() {
        val file = assertIs<ModelFile.Project>(ModelFile.read("bracket.3mf", helperProject("modifier_part", "support_blocker")))
        assertEquals(setOf(PartKind.Modifier, PartKind.SupportBlocker), file.helpers.kinds)
        assertEquals(20f, file.plates.single().models.single().mesh.bounds().size.z)
        // Nothing but a modifier: without it the plate would be empty.
        val alone = Zip.read(helperProject("modifier_part")).mapValues { (name, b) -> if (name.endsWith("model_settings.config")) b.decodeToString().replace("normal_part", "modifier_part").encodeToByteArray() else b }
        ModelFile.read("bracket.3mf", Zip.write(alone.toList())).helpers.let { assertTrue(it.alone); assertFalse(it.canBeLeftOut); assertTrue(it.workInPrint) }
        // Nor does an object without any triangles make it worth opening.
        val hollow = alone + mapOf("3D/3dmodel.model" to alone.getValue("3D/3dmodel.model").decodeToString().replace("</resources>", """<object id="10">${meshXml(Mesh.empty)}</object></resources>""").replace("</build>", """<item objectid="10"/></build>""").encodeToByteArray(),
            "Metadata/model_settings.config" to alone.getValue("Metadata/model_settings.config").decodeToString().replace("</plate>", """<model_instance><metadata key="object_id" value="10"/><metadata key="instance_id" value="0"/></model_instance></plate>""").encodeToByteArray())
        assertIs<ModelFile.Project>(ModelFile.read("bracket.3mf", Zip.write(hollow.toList()))).let { assertEquals(1, it.plates.single().models.size); assertTrue(it.helpers.alone) }
        // On no plate: not opened, so nothing to ask about.
        val files = Zip.read(helperProject("negative_part"))
        val model = files.getValue("3D/3dmodel.model").decodeToString().replace("</resources>", """<object id="10">$cube</object></resources>""").replace("</build>", """<item objectid="10"/></build>""")
        val config = files.getValue("Metadata/model_settings.config").decodeToString().replace("""key="object_id" value="9"""", """key="object_id" value="10"""")
        val other = assertIs<ModelFile.Project>(ModelFile.read("bracket.3mf", Zip.write((files + mapOf("3D/3dmodel.model" to model.encodeToByteArray(), "Metadata/model_settings.config" to config.encodeToByteArray())).toList())))
        assertTrue(other.helpers.isEmpty); assertEquals(1, other.plates.single().models.size)
    }
}
