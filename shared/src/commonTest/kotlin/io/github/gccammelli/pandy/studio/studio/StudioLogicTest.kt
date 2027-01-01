// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.SceneObject
import io.github.gccammelli.pandy.studio.io.Stl
import io.github.gccammelli.pandy.studio.io.ThreeMf
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.model.Vec3
import io.github.gccammelli.pandy.studio.slicer.*
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class StudioLogicTest {
    private val gcode = "; total layer number: 2\nM83\n; CHANGE_LAYER\n; Z_HEIGHT: 0.2\n; FEATURE: Outer wall\nG1 X1 Y0 Z0.2 E0.5\n; CHANGE_LAYER\n; Z_HEIGHT: 0.4\n; FEATURE: Outer wall\nG1 X2 Y0 Z0.4 E0.5\n"
    private fun run(code: Int = 0, message: String = "Success.", sliced: ByteArray? = Zip.write(listOf("Metadata/plate_1.gcode" to gcode.encodeToByteArray()))) =
        SliceRun(SliceOutcome(code, message), code, sliced, 5, listOf("a", "b", "c", "d"), null)
    private fun host(slice: suspend (SliceJob, (String) -> Unit) -> SliceRun) = object : Platform by StudioTestHost() {
        override suspend fun slice(job: SliceJob, onLog: (String) -> Unit) = slice(job, onLog)
    }

    // ---------- Shapes ----------

    @Test fun everySampleShapeIsAClosedSolidOfTheExpectedSize() {
        assertEquals(listOf("Cube", "Gear", "Vase", "Torus"), Shapes.samples.map { it.first })
        for ((name, make) in Shapes.samples) {
            val m = make()
            assertEquals(0, m.indices.size % 3, name)
            assertTrue(m.indices.all { it in 0 until m.vertexCount }, name)
            assertTrue(m.volume() > 0f, name)
        }
        val cube = Shapes.box(20f, 20f, 20f); assertEquals(8000f, cube.volume(), 1f)
        val torus = Shapes.torus().bounds(); assertEquals(44f, torus.size.x, 0.5f); assertEquals(12f, torus.size.z, 0.5f)
        val vase = Shapes.vase().bounds(); assertEquals(90f, vase.size.z, 0.01f)
        val gear = Shapes.gear().bounds(); assertEquals(8f, gear.size.z, 0.01f); assertEquals(40f, gear.size.x, 1f)
        val cone = Shapes.lathe(listOf(0f to 0f, 10f to 0f, 0f to 10f), 8); assertEquals(8 * 2, cone.triangleCount); assertEquals(10f, cone.bounds().size.z, 0.01f)
    }

    // ---------- Schema ----------

    @Test fun theSchemaLoadsOptionsAndLayoutAndTellsTheirKinds() {
        val files = mapOf(
            "pandy/schema.json" to """{"a":{"type":"coBool"},"b":{"type":"coEnum","enum":["x","y"],"enum_labels":["Ex","Why"],"extra":1},"c":{"type":"coInts","min":1.0,"max":5.0},"d":{"type":"coPercent"},"e":{"type":"coString"}}""",
            "pandy/layout.json" to """{"process":[{"page":"Quality","groups":[{"title":"Layer","options":["a","b"]}]}],"filament":[]}""",
        )
        val s = Schema.load { files[it] }
        assertEquals("Quality", s.layout.process.single().page); assertEquals(listOf("a", "b"), s.layout.process.single().groups.single().options)
        assertTrue(s["a"]!!.isBool); assertFalse(s["a"]!!.isNumber)
        assertTrue(s["b"]!!.isEnum); assertEquals("Why", s["b"]!!.labelOf("y")); assertEquals("zzz", s["b"]!!.labelOf("zzz"))
        assertTrue(s["c"]!!.isNumber && s["c"]!!.isInt && s["c"]!!.isVector); assertEquals(5.0, s["c"]!!.max)
        assertTrue(s["d"]!!.isNumber && !s["d"]!!.isInt); assertFalse(s["e"]!!.isNumber)
        assertNull(s["missing"])
        val empty = Schema.load { null }
        assertTrue(empty.options.isEmpty()); assertTrue(empty.layout.process.isEmpty() && empty.layout.filament.isEmpty())
    }

    @Test fun theSchemaReadsBackTextsWhoseUtf8BytesCameAsOneCharacterEach() {
        // What the engines shipped so far carry: "°" as "Â°", "mm²" as "mmÂ²", "∆" as "â\u0088\u0086".
        val files = mapOf("pandy/schema.json" to """{
            "angle":{"type":"coFloat","label":"Threshold angle","sidetext":"\u00c2\u00b0","tooltip":"Below 30\u00c2\u00b0 it needs support"},
            "temp":{"type":"coInt","sidetext":"\u00c2\u00b0C","full_label":"Nozzle \u00c2\u00b0C","category":"Temp \u00e2\u0088\u0086"},
            "area":{"type":"coFloat","sidetext":"mm\u00c2\u00b2 or %"},
            "good":{"type":"coFloat","sidetext":"\u00b0","label":"Caf\u00e9 \u2206","tooltip":"plain","category":"\u2206T"}
        }""")
        val s = Schema.load { files[it] }
        assertEquals("°", s["angle"]!!.sidetext); assertEquals("Below 30° it needs support", s["angle"]!!.tooltip); assertEquals("Threshold angle", s["angle"]!!.label)
        assertEquals("°C", s["temp"]!!.sidetext); assertEquals("Nozzle °C", s["temp"]!!.full_label); assertEquals("Temp ∆", s["temp"]!!.category); assertNull(s["temp"]!!.label)
        assertEquals("mm² or %", s["area"]!!.sidetext)
        // Text that is already right stays: a lone "°" or "é" is no UTF-8 sequence, and "∆" is no byte.
        assertEquals("°", s["good"]!!.sidetext); assertEquals("Café ∆", s["good"]!!.label); assertEquals("plain", s["good"]!!.tooltip); assertEquals("∆T", s["good"]!!.category)
    }

    // ---------- Scene ----------

    @Test fun theBedComesFromThePrinterAreaAndFallsBackToTheDefault() {
        val bed = Bed.of(listOf("10x20", "270x20", "270x180", "10x180"), "300")
        assertEquals(Bed(10f, 20f, 260f, 160f, 300f), bed); assertEquals(140f, bed.centerX); assertEquals(100f, bed.centerY)
        assertEquals(Bed(), Bed.of(null, null)); assertEquals(Bed(), Bed.of(listOf("bad", "1x"), "x"))
        assertEquals(256f, Bed.of(listOf("0x0", "100x100"), "oops").height)
    }

    @Test fun aPlateObjectSitsOnTheBedAtItsPositionAndCopiesItsPlacement() {
        val o = PlateObject.of(1, SceneObject("cube", Shapes.box(10f, 20f, 30f), Mat4.translation(100f, 100f, 50f)))
        assertEquals(105f, o.x); assertEquals(110f, o.y)
        var b = o.worldBounds(); assertEquals(0f, b.min.z, 0.001f); assertEquals(30f, b.max.z, 0.001f)
        o.rotX = 90f; b = o.worldBounds(); assertEquals(0f, b.min.z, 0.001f); assertEquals(20f, b.max.z, 0.01f)
        o.rotX = 0f; o.rotY = 90f; assertEquals(10f, o.worldBounds().max.z, 0.01f)
        o.rotY = 0f; o.scale = Vec3(2f, 1f, 1f); assertEquals(20f, o.localBounds().size.x, 0.01f)
        o.filament = 2; o.rotZ = 30f
        val c = o.copy(7)
        assertEquals(7, c.id); assertEquals("cube", c.name); assertEquals(2, c.filament); assertEquals(30f, c.rotZ); assertEquals(Vec3(2f, 1f, 1f), c.scale); assertSame(o.mesh, c.mesh)
    }

    @Test fun theSceneArrangesCentresAndFlagsObjectsOutsideTheBed() {
        val scene = Scene(); scene.bed = Bed(0f, 0f, 100f, 100f, 50f)
        assertEquals(1L, scene.newId()); assertEquals(2L, scene.newId())
        val a = PlateObject(10, "a", Shapes.box(40f, 40f, 10f)); val b = PlateObject(11, "b", Shapes.box(30f, 30f, 10f)); val c = PlateObject(12, "c", Shapes.box(30f, 30f, 10f))
        val v0 = scene.version
        scene.add(a); scene.add(b); scene.add(c)
        assertEquals(12L, scene.selected); assertSame(c, scene.selection); assertTrue(scene.version > v0)
        scene.arrange()
        assertTrue(scene.outside().isEmpty())
        val all = scene.objects.map { it.worldBounds() }.reduce { x, y -> x.union(y) }
        assertEquals(50f, all.center.x, 0.01f); assertEquals(50f, all.center.y, 0.01f)
        val boxes = scene.objects.map { it.worldBounds() }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) assertTrue(
            boxes[i].max.x <= boxes[j].min.x || boxes[j].max.x <= boxes[i].min.x || boxes[i].max.y <= boxes[j].min.y || boxes[j].max.y <= boxes[i].min.y, "$i overlaps $j")
        a.x = 500f; assertEquals(listOf(a), scene.outside())
        a.x = 50f; a.scale = Vec3(1f, 1f, 10f); assertEquals(listOf(a), scene.outside())
        assertEquals(listOf("a", "b", "c"), scene.sceneObjects().map { it.name })
        scene.remove(12); assertNull(scene.selected); assertNull(scene.selection); assertEquals(2, scene.objects.size)
        scene.remove(10); assertEquals(1, scene.objects.size)
        Scene().arrange() // nothing to lay out
    }

    // ---------- Studio ----------

    private fun loaded(p: Platform = StudioTestHost()) = runBlocking { Studio(p, this).also { it.load().join() } }

    @Test fun thePrintersOwnPlateAndNoGoZoneAreDrawnWhenThePluginHasThem() {
        val files = io.github.gccammelli.pandy.studio.ui.studioTestProfiles.toMutableMap()
        files["profiles/BBL/machine/x1c.json"] = files.getValue("profiles/BBL/machine/x1c.json").replace("\"printable_height\":\"250\"",
            "\"printable_height\":\"250\",\"printable_area\":[\"0x0\",\"256x0\",\"256x256\",\"0x256\"],\"bed_exclude_area\":[\"0x0\",\"18x0\",\"18x28\",\"0x28\"]")
        files["profiles/BBL/machine/Bambu Lab X1 Carbon.json"] = """{"type":"machine_model","name":"Bambu Lab X1 Carbon","bed_model":"bbl-3dp-X1.stl"}"""
        val host = StudioTestHost(files)
        host.plates["bbl-3dp-X1.stl"] = Stl.writeBinary(Shapes.box(258f, 276f, 0.4f))
        val s = loaded(host)
        assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", s.printer?.name)
        assertEquals(4, s.scene.bed.exclude.size)
        assertEquals(Shapes.box(258f, 276f, 0.4f).triangleCount, s.scene.bed.plate?.triangleCount)
        // A printer whose model names no plate keeps the plain rectangle.
        s.choosePrinter(s.printers.flatMap { it.nozzles }.first { "A1 mini" in it.name })
        runBlocking { kotlinx.coroutines.delay(50) }
        assertNull(s.scene.bed.plate); assertTrue(s.scene.bed.exclude.isEmpty())
    }

    /** Two plates side by side in the build, as Bambu Studio lays them out: plate 1 holds "one", plate 2 "two" and "three". */
    private fun twoPlateProject(): ByteArray {
        val cube = Shapes.box(10f, 10f, 10f)
        val model = ThreeMf.writePlain(listOf(
            SceneObject("one", cube, Mat4.translation(100f, 100f, 0f)),
            SceneObject("two", cube, Mat4.translation(400f, 100f, 0f)),
            SceneObject("three", cube, Mat4.translation(440f, 100f, 0f))))
        val plates = """<config><plate><metadata key="plater_id" value="2"/><metadata key="plater_name" value="Gears &amp; pins"/><model_instance><metadata key="object_id" value="2"/></model_instance>
            <model_instance><metadata key="object_id" value="3"/></model_instance></plate>
            <plate><metadata key="plater_id" value="1"/><model_instance><metadata key="object_id" value="1"/></model_instance></plate></config>"""
        return Zip.write(Zip.read(model).toList() + listOf("Metadata/model_settings.config" to plates.encodeToByteArray(),
            "Metadata/project_settings.config" to "{}".encodeToByteArray()), true)
    }

    @Test fun aProjectOpensAllItsPlatesEachCentredOnTheBed() {
        val project = twoPlateProject()
        assertEquals(listOf(1 to "", 2 to "Gears & pins"), projectPlates(project)!!.map { it.id to it.name }) // in plate order, names unescaped
        assertEquals(setOf("2" to 0, "3" to 0), projectPlateObjects(project, 2)); assertEquals(emptySet(), projectPlateObjects(project, 5))
        assertNull(projectPlateObjects(ThreeMf.writePlain(emptyList()), 1)) // a plain model names no plates
        val s = loaded()
        s.addSample("old", Shapes.box(10f, 10f, 10f))
        s.state = SliceState.Failed("old")
        s.openProject(project, plate = 2)
        assertEquals(listOf(listOf("one"), listOf("two", "three")), s.scene.plates.map { p -> p.objects.map { it.name } }) // what was there is replaced
        assertEquals(1, s.scene.current); assertEquals("Gears & pins", s.scene.plates[1].name)
        assertEquals(listOf("two", "three"), s.scene.objects.map { it.name }); assertNull(s.scene.selected); assertEquals(SliceState.Idle, s.state)
        s.scene.plates.forEach { p ->
            val all = p.objects.map { it.worldBounds() }.reduce { a, b -> a.union(b) }
            assertEquals(s.scene.bed.centerX, all.center.x, 0.01f); assertEquals(s.scene.bed.centerY, all.center.y, 0.01f)
        }
        assertEquals(40f, s.scene.objects[1].x - s.scene.objects[0].x, 0.01f) // the plate's own layout is kept
        assertEquals(listOf("two", "three"), s.job()!!.let { ThreeMf.read(it.model3mf).map { o -> o.name } }) // only the plate being edited is sliced
        s.openProject(project, plate = 5) // no such plate: the first
        assertEquals(2, s.scene.plates.size); assertEquals(0, s.scene.current)
        assertFailsWith<IllegalArgumentException> { s.openProject(Zip.write(listOf("3D/3dmodel.model" to "<model/>".encodeToByteArray(), "Metadata/project_settings.config" to "{}".encodeToByteArray()))) }
        assertEquals(2, s.scene.plates.size) // a project that can't be read leaves the editor as it was
    }

    @Test fun anAddedProjectBringsItsPlatesAfterTheOthers() {
        val s = loaded()
        s.addFile("project.3mf", twoPlateProject()) // the empty plate takes the first
        assertEquals(listOf(listOf("one"), listOf("two", "three")), s.scene.plates.map { p -> p.objects.map { it.name } }); assertEquals(0, s.scene.current)
        s.selectPlate(1)
        s.addFile("project.3mf", twoPlateProject())
        assertEquals(4, s.scene.plates.size); assertEquals(2, s.scene.current); assertEquals(listOf("one"), s.scene.objects.map { it.name })
        assertEquals(listOf("", "Gears & pins", "", "Gears & pins"), s.scene.plates.map { it.name })
        assertEquals(6, s.scene.allObjects.map { it.id }.distinct().size)
        s.addPlate(); s.addPlate(); s.selectPlate(4) // an empty plate before another: the project's plates go after the last
        s.addFile("project.3mf", twoPlateProject())
        assertEquals(listOf(1, 2, 1, 2, 0, 0, 1, 2), s.scene.plates.map { it.objects.size }); assertEquals(6, s.scene.current)
    }

    @Test fun platesAreAddedSwitchedRemovedAndObjectsMovedBetweenThem() {
        val s = loaded()
        s.addSample("a", Shapes.box(10f, 10f, 10f)); s.addSample("b", Shapes.box(10f, 10f, 10f))
        val a = s.scene.objects.first { it.name == "a" }
        s.state = SliceState.Failed("old"); s.scene.mode = ViewMode.PREVIEW
        s.moveToPlate(a.id, 1) // past the last plate: a new one
        assertEquals(2, s.scene.plates.size); assertEquals(listOf("b"), s.scene.objects.map { it.name }); assertEquals(listOf(a), s.scene.plates[1].objects)
        assertEquals(SliceState.Idle, s.state); assertEquals(ViewMode.PREPARE, s.scene.mode)
        val x = a.x
        s.selectPlate(1); assertEquals(listOf(a), s.scene.objects.toList()); assertEquals(x, a.x) // it keeps its place on the bed
        s.scene.selected = a.id
        s.moveToPlate(a.id, 1); assertEquals(listOf(a), s.scene.objects.toList()) // already there
        s.moveToPlate(a.id, 0); assertTrue(s.scene.objects.isEmpty()); assertNull(s.scene.selected)
        s.moveToPlate(a.id, 9); assertEquals(2, s.scene.plates.size) // not on this plate: no new plate either
        assertFailsWith<IllegalArgumentException> { s.moveToPlate(a.id, -1) }
        s.addPlate(); assertEquals(3, s.scene.plates.size); assertEquals(2, s.scene.current)
        s.removePlate(1); assertEquals(1, s.scene.current) // the plate being edited moves down with the others
        s.removePlate(1); assertEquals(0, s.scene.current)
        s.scene.selected = a.id
        s.removePlate(0) // the last plate is emptied, not removed
        assertEquals(1, s.scene.plates.size); assertTrue(s.scene.objects.isEmpty()); assertNull(s.scene.selected)
        assertFailsWith<IllegalArgumentException> { s.selectPlate(3) }
        assertFailsWith<IllegalArgumentException> { s.scene.removePlate(3) }
        assertFailsWith<IllegalArgumentException> { s.scene.replacePlates(emptyList()) }
    }

    @Test fun removingAPlateBeforeTheOneBeingEditedKeepsEditingIt() {
        val scene = Scene()
        scene.addPlate("b"); scene.addPlate("c"); scene.selectPlate(2)
        val kept = PlateObject(scene.newId(), "kept", Shapes.box(1f, 1f, 1f)); scene.add(kept)
        scene.removePlate(0); assertEquals("c", scene.plates[scene.current].name)
        assertEquals(kept.id, scene.selected) // removing another plate keeps the selection
        scene.removePlate(0); assertEquals("c", scene.plates[scene.current].name)
        scene.selectPlate(0); assertEquals(0, scene.current)
    }

    @Test fun filamentChangesReachObjectsOnEveryPlate() {
        val s = loaded()
        s.addSample("a", Shapes.box(10f, 10f, 10f))
        s.setFilament(1, s.filamentChoices.first())
        s.scene.objects.single().filament = 1
        s.moveToPlate(s.scene.objects.single().id, 1)
        s.removeFilament(1)
        assertEquals(0, s.scene.plates[1].objects.single().filament)
    }

    @Test fun anObjectWithInstancesOnTwoPlatesOpensOnlyThisPlatesInstance() {
        val cube = Shapes.box(10f, 10f, 10f)
        val model = ThreeMf.writePlain(listOf(SceneObject("cube", cube, Mat4.translation(100f, 100f, 0f)), SceneObject("cube", cube, Mat4.translation(400f, 100f, 0f))))
        // Both build items name object 1 as two instances, as when one object is copied to a second plate.
        val oneObject = Zip.read(model).toMutableMap().also { e -> e["3D/3dmodel.model"] = e.getValue("3D/3dmodel.model").decodeToString().replace("objectid=\"2\"", "objectid=\"1\"").encodeToByteArray() }
        val plates = """<config><plate><metadata key="plater_id" value="1"/><model_instance><metadata key="object_id" value="1"/><metadata key="instance_id" value="0"/></model_instance></plate>
            <plate><metadata key="plater_id" value="2"/><model_instance><metadata key="object_id" value="1"/><metadata key="instance_id" value="1"/></model_instance></plate></config>"""
        val project = Zip.write(oneObject.toList() + listOf("Metadata/model_settings.config" to plates.encodeToByteArray(), "Metadata/project_settings.config" to "{}".encodeToByteArray()), true)
        assertEquals(1, ThreeMf.read(project, projectPlateObjects(project, 2)).size)
        assertEquals(400f, ThreeMf.read(project, projectPlateObjects(project, 2)).single().transform.m[12], 0.01f)
    }

    @Test fun filamentsCanBeAddedRecolouredAndRemovedWithObjectsFollowing() {
        val s = loaded(); val pla = s.filamentChoices.first { "PLA" in it.name }; val petg = s.filamentChoices.first { "PETG" in it.name }
        assertEquals(listOf("#00AE42"), s.scene.colors)
        s.setFilament(1, petg)
        assertEquals(listOf("#00AE42", "#E0409C"), s.scene.colors)
        s.setFilament(1, pla, "#112233"); assertEquals("#112233", s.filaments[1].second)
        s.setColor(0, "#ABCDEF"); s.setColor(9, "#000000")
        assertEquals(listOf("#ABCDEF", "#112233"), s.scene.colors)
        s.addSample("cube", Shapes.box(10f, 10f, 10f)); s.scene.objects.single().filament = 1
        s.removeFilament(1)
        assertEquals(0, s.scene.objects.single().filament); assertEquals(1, s.filaments.size)
        s.removeFilament(0); assertEquals(1, s.filaments.size)
    }

    @Test fun settingsOverridesAreKeptOnlyWhenTheyDifferFromThePreset() {
        val s = loaded()
        assertEquals("0.2", s.value("layer_height")!!.first)
        s.set("layer_height", Setting.One("0.3")); assertEquals("0.3", s.value("layer_height")!!.first)
        s.set("layer_height", Setting.One("0.2")); assertTrue(s.overrides.isEmpty())
        s.set("layer_height", Setting.One("0.1")); s.reset("layer_height"); assertTrue(s.overrides.isEmpty())
        for (blocked in BLOCKED_OPTIONS) { s.set(blocked, Setting.One("1")); assertFalse(blocked in s.overrides, blocked) }
        for (runsOrWritesCode in listOf("post_process", "slicing_pipeline_plugin", "print_plugin_config_overrides", "process_change_extrusion_role_gcode"))
            assertTrue(runsOrWritesCode in BLOCKED_OPTIONS, runsOrWritesCode)
        // Settings that change nothing are not offered, whether or not a preset names them.
        val idle = listOf("max_volumetric_extrusion_rate_slope_positive", "max_volumetric_extrusion_rate_slope_negative", "outer_wall_filament_id", "internal_solid_filament_id")
        val schema = Schema((idle + "inner_wall_filament_id").associateWith { OptionDef("coInt") }, Layout(listOf(SettingsPage("Others", listOf(OptionGroup("All", idle + "inner_wall_filament_id")))), emptyList()))
        for (named in listOf(true, false)) assertEquals(listOf("inner_wall_filament_id"), schema.processPages { named }.single().groups.single().options)
        s.set("layer_height", Setting.One("0.3")); s.chooseProcess(s.processes.single()); assertEquals("0.3", s.value("layer_height")!!.first)
        assertNull(s.value("nonexistent"))
    }

    @Test fun addingModelsDuplicatingAndInvalidatingResetTheLastSlice() {
        val s = loaded()
        s.addSample("cube", Shapes.box(10f, 10f, 10f)); s.addSample("cube2", Shapes.box(10f, 10f, 10f))
        assertEquals(2, s.scene.objects.size); assertTrue(s.scene.outside().isEmpty())
        val id = s.scene.objects.first().id
        s.state = SliceState.Failed("old"); s.scene.mode = ViewMode.PREVIEW
        s.duplicate(id); s.duplicate(999)
        assertEquals(3, s.scene.objects.size); assertEquals(SliceState.Idle, s.state); assertEquals(ViewMode.PREPARE, s.scene.mode)
        assertEquals(s.scene.objects.last().id, s.scene.selected)
    }

    @Test fun filesOfBothFormatsLandOnThePlate() {
        val s = loaded()
        s.addFile("Part.STL", Stl.writeBinary(Shapes.box(10f, 10f, 10f)))
        assertEquals("Part", s.scene.objects.single().name); assertEquals(s.scene.bed.centerX, s.scene.objects.single().x, 0.01f)
        val three = ThreeMf.writePlain(listOf(SceneObject("holder", Shapes.box(10f, 10f, 10f), Mat4.translation(30f, 40f, 0f))))
        s.addFile("holder.3mf", three)
        assertEquals(2, s.scene.objects.size)
        assertFailsWith<IllegalArgumentException> { s.addFile("project.3mf", Zip.write(listOf("3D/3dmodel.model" to "<model/>".encodeToByteArray(), "Metadata/project_settings.config" to "{}".encodeToByteArray()))) }
    }

    /** Projects can't be saved, so what is in the editor goes only once all of what takes its place is there. */
    @Test fun aModelThatCannotBeMadeLeavesTheOldProject() {
        val s = loaded(); val cube = Shapes.box(10f, 10f, 10f)
        s.addSample("old", cube)
        val model = PlacedModel.of(SceneObject("new", cube, Mat4.identity()))
        for (replace in listOf(true, false)) for (bad in 0..1) for (placed in listOf(true, false)) {
            val models = object : AbstractList<PlacedModel>() { override val size = 2; override fun get(index: Int) = if (index == bad) throw OutOfMemoryError() else model }
            assertFailsWith<OutOfMemoryError> { s.addFile(ModelFile.Models(models, placed), 1, replace) }
            assertFailsWith<OutOfMemoryError> { s.addFile(ModelFile.Project(listOf(ModelFile.Plate(1, "", listOf(model)), ModelFile.Plate(2, "", models))), 1, replace) }
            assertEquals(listOf(listOf("old")), s.scene.plates.map { p -> p.objects.map { it.name } })
        }
        val broken = Shapes.box(10f, 10f, 10f).also { it.indices[0] = 99 }
        assertFailsWith<IllegalArgumentException> { s.addSample("broken", broken, replace = true) }
        assertEquals(listOf("old"), s.scene.allObjects.map { it.name })
    }

    /** Arranging comes last and looks at every mesh, so it can still fail when the new models stand on the plate already. */
    @Test fun aFailureWhileArrangingLeavesEverythingWhereItWas() {
        val s = loaded(); val cube = Shapes.box(10f, 10f, 10f)
        s.addSample("one", cube); s.addPlate(); s.addSample("two", cube); s.addSample("three", cube)
        s.scene.objects[0].let { it.x = 33f; it.y = 44f }; s.scene.selected = s.scene.objects[0].id
        fun state() = listOf(s.scene.plates.map { p -> p.name to p.objects.map { listOf(it.id, it.name, it.x, it.y) } }, s.scene.current, s.scene.selected)
        val before = state(); val plates = s.scene.plates.toList()
        val good = PlacedModel.of(SceneObject("good", cube, Mat4.identity()))
        val bad = PlacedModel.of(SceneObject("bad", Shapes.box(10f, 10f, 10f), Mat4.identity())).also { it.mesh.indices[0] = 99 }
        for (replace in listOf(true, false)) {
            assertFailsWith<IllegalArgumentException> { s.addFile(ModelFile.Models(listOf(good, bad), placed = false), 1, replace) }
            assertEquals(before, state()); assertEquals(plates, s.scene.plates.toList())
        }
        // A sample joins what is there, and arranges it: here it is an old model that can't be looked at any more.
        s.scene.objects[1].mesh.indices[0] = 99; s.scene.objects[1].rotZ = 90f // turned, so its size has to be measured again
        assertFailsWith<IllegalArgumentException> { s.addSample("four", Shapes.box(5f, 5f, 5f)) }
        assertEquals(before, state())
        s.addSample("five", cube, replace = true); assertEquals(listOf("five"), s.scene.allObjects.map { it.name })
    }

    /** A change that failed changed nothing, so a plate that is sliced stays sliced; one that worked drops the slice. */
    @Test fun aSliceOutlivesAChangeThatFailed() = runBlocking<Unit> {
        val host = object : Platform by StudioTestHost() {
            override suspend fun slice(job: SliceJob, onLog: (String) -> Unit) = SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(listOf("Metadata/plate_1.gcode" to "G1 X1".encodeToByteArray())), 1, emptyList(), null)
        }
        val s = Studio(host, this); s.load().join(); val cube = Shapes.box(10f, 10f, 10f)
        s.addSample("old", cube); s.slice(); while (s.state is SliceState.Running) kotlinx.coroutines.yield()
        val sliced = assertIs<SliceState.Done>(s.state); val shown = listOf(s.scene.preview, s.scene.mode, s.scene.layerLow, s.scene.layerHigh)
        val bad = PlacedModel.of(SceneObject("bad", Shapes.box(10f, 10f, 10f), Mat4.identity())).also { it.mesh.indices[0] = 99 }
        for (replace in listOf(true, false)) {
            assertFailsWith<IllegalArgumentException> { s.addFile(ModelFile.Models(listOf(bad, bad), placed = false), 1, replace) }
            assertSame(sliced, s.state); assertEquals(shown, listOf(s.scene.preview, s.scene.mode, s.scene.layerLow, s.scene.layerHigh)); assertEquals(listOf("old"), s.scene.allObjects.map { it.name })
        }
        s.addSample("new", cube); assertEquals(SliceState.Idle, s.state); assertNull(s.scene.preview)
    }

    @Test fun aPlainFilesOwnLayoutIsKeptAndOneWithoutObjectsIsRefused() {
        val s = loaded(); val cube = Shapes.box(10f, 10f, 10f)
        val pair = listOf(SceneObject("one", cube, Mat4.translation(30f, 40f, 0f)), SceneObject("two", cube, Mat4.translation(70f, 40f, 0f)))
        s.addFile("pair.3mf", ThreeMf.writePlain(pair))
        assertEquals(40f, s.scene.objects[1].x - s.scene.objects[0].x, 0.01f); assertEquals(s.scene.objects[0].y, s.scene.objects[1].y, 0.01f)
        assertTrue("no objects" in assertFailsWith<IllegalArgumentException> { s.addFile("empty.3mf", ThreeMf.writePlain(emptyList()), replace = true) }.message!!)
        assertEquals(2, s.scene.objects.size)
    }

    @Test fun aProjectThatNamesNoPlatesIsOnePlateAndAnEmptyPlateStaysEmpty() {
        val s = loaded(); val model = ThreeMf.writePlain(listOf(SceneObject("one", Shapes.box(10f, 10f, 10f), Mat4.translation(400f, 40f, 0f))))
        fun project(settings: String) = Zip.write(Zip.read(model).toList() + ("Metadata/model_settings.config" to settings.encodeToByteArray()))
        for (none in listOf("<config/>", "<config><plate></plate></config>")) {
            s.addFile("project.3mf", project(none), replace = true)
            assertEquals(listOf(listOf("one")), s.scene.plates.map { p -> p.objects.map { it.name } })
            assertEquals(s.scene.bed.centerX, s.scene.objects.single().x, 0.01f)
        }
        s.addFile("project.3mf", project("""<config><plate><metadata key="plater_id" value="1"/></plate><plate><metadata key="plater_id" value="2"/>
            <model_instance><metadata key="object_id" value="1"/></model_instance></plate></config>"""), replace = true)
        assertEquals(listOf(0, 1), s.scene.plates.map { it.objects.size })
    }

    @Test fun theJobAndTheUsedFilamentsDescribeThePlate() {
        val s = loaded()
        assertNull(s.job()); assertFalse(s.canSlice)
        s.addSample("cube", Shapes.box(10f, 10f, 10f)); s.addSample("b", Shapes.box(10f, 10f, 10f))
        assertTrue(s.canSlice)
        // The plate type travels in the 3MF's plate settings (the slicers ignore it in the process settings).
        fun plateSettings(job: SliceJob) = Zip.read(job.model3mf)["Metadata/model_settings.config"]!!.decodeToString()
        val defaultJob = s.job()!!
        assertTrue(defaultJob.processOverrides.isEmpty())
        assertTrue("<metadata key=\"bed_type\" value=\"Textured PEI Plate\"/>" in plateSettings(defaultJob))
        assertEquals(2, Regex("<model_instance>").findAll(plateSettings(defaultJob)).count()) // both objects on the plate
        s.set("layer_height", Setting.One("0.3"))
        val job = s.job()!!
        assertEquals("Bambu Lab X1 Carbon 0.4 nozzle", job.printer); assertEquals("0.20mm Standard @BBL X1C", job.process)
        assertEquals(listOf("Bambu PLA Basic @BBL X1C"), job.filaments)
        assertEquals(mapOf("layer_height" to Setting.One("0.3")), job.processOverrides)
        s.choosePlate(BuildPlate.COOL)
        val coolJob = s.job()!!
        assertTrue("<metadata key=\"bed_type\" value=\"Cool Plate\"/>" in plateSettings(coolJob))
        assertNotEquals(job, coolJob)
        assertEquals(listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42")), s.usedFilaments())
        s.setFilament(1, s.filamentChoices.first { "PETG" in it.name }, "#123456"); s.scene.objects.last().filament = 1
        assertEquals(listOf(mapOf("id" to "1", "type" to "PLA", "color" to "#00AE42"), mapOf("id" to "2", "type" to "PETG", "color" to "#123456")), s.usedFilaments())
        // A filament that only supports or a part of the object is printed with has to be loaded as well.
        s.scene.objects.forEach { it.filament = 0 }; assertEquals(listOf("1"), s.usedFilaments().map { it["id"] })
        s.set("inner_wall_filament_id", Setting.One("2")); assertEquals(listOf("1", "2"), s.usedFilaments().map { it["id"] })
        s.set("inner_wall_filament_id", Setting.One("0")); assertEquals(listOf("1"), s.usedFilaments().map { it["id"] })
        s.set("enable_support", Setting.One("1")); s.set("support_filament", Setting.One("2")); assertEquals(listOf("1", "2"), s.usedFilaments().map { it["id"] })
        s.set("support_filament", Setting.One("3")); assertEquals(listOf("1"), s.usedFilaments().map { it["id"] }) // the job has two
        s.scene.objects.forEach { it.filament = 5 }; assertTrue(s.usedFilaments().isEmpty())
    }

    @Test fun plateChoiceIsSavedAndRestoredAndFlagsIncompatibleFilaments() {
        val host = StudioTestHost()
        val s = loaded(host)
        val petg = s.filamentChoices.first { "PETG" in it.name }
        s.setFilament(1, petg)
        assertEquals(listOf(petg), s.incompatibleFilaments(BuildPlate.COOL))
        assertTrue(s.incompatibleFilaments(BuildPlate.TEXTURED_PEI).isEmpty())
        s.choosePlate(BuildPlate.COOL)
        assertEquals("Cool Plate", host.settings["plate"])
        assertEquals(BuildPlate.COOL, loaded(host).plate)
    }

    @Test fun aSuccessfulSliceLoadsThePreviewAndReportsProgress() = runBlocking {
        val lines = mutableListOf<SliceState>()
        lateinit var s: Studio
        s = Studio(host { _, log -> log("Initializing StaticPrintConfigs"); lines += s.state; log("unrelated"); log("export_gcode"); lines += s.state; run() }, this)
        s.load().join()
        s.slice(); assertEquals(SliceState.Idle, s.state) // nothing on the plate yet
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.slice(); assertIs<SliceState.Running>(s.state)
        while (s.state !is SliceState.Done) kotlinx.coroutines.yield()
        assertEquals(SliceState.Running("Starting", .02f), lines[0]); assertEquals(SliceState.Running("Writing G-code", .8f), lines[1])
        val done = s.state as SliceState.Done
        assertEquals(2, done.gcode.layers.size); assertEquals(ViewMode.PREVIEW, s.scene.mode); assertSame(done.gcode, s.scene.preview)
        assertEquals(1, s.scene.layerLow); assertEquals(2, s.scene.layerHigh)
        s.set("layer_height", Setting.One("0.3")); assertEquals(SliceState.Idle, s.state); assertNull(s.scene.preview)
    }

    @Test fun aFailedSliceSaysWhy() = runBlocking {
        var next: () -> SliceRun = { run(code = 3, message = "Object too tall.") }
        val s = Studio(host { _, _ -> next() }, this); s.load().join(); s.addSample("cube", Shapes.box(10f, 10f, 10f))
        suspend fun slice(): SliceState { s.slice(); while (s.state is SliceState.Running) kotlinx.coroutines.yield(); return s.state }
        assertEquals(SliceState.Failed("Object too tall."), slice())
        next = { SliceRun(null, 1, null, 1, listOf("x", "l1", "l2", "l3"), null) }
        assertEquals(SliceState.Failed("The slicer stopped (code 1).\nl1\nl2\nl3"), slice())
        next = { throw IllegalStateException("plugin crashed") }
        assertEquals(SliceState.Failed("plugin crashed"), slice())
        s.cancel(); assertEquals(SliceState.Idle, s.state)
    }

    @Test fun aSliceThatTakesTooLongEndsAndSaysSo() = runBlocking {
        val s = Studio(host { _, _ -> kotlinx.coroutines.withTimeout(20) { kotlinx.coroutines.awaitCancellation() } }, this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.slice()
        kotlinx.coroutines.withTimeoutOrNull(2000) { while (s.state is SliceState.Running) kotlinx.coroutines.delay(10) }
        assertEquals<SliceState>(SliceState.Failed("Slicing took too long and was stopped."), s.state)
    }

    @Test fun aSlicedFileThatCannotBeReadIsAFailureNotACrash() = runBlocking {
        val whole = Zip.write(listOf("Metadata/plate_1.gcode" to (1..2000).joinToString("\n") { "G1 X$it Y${it * 7 % 256} E0.5" }.encodeToByteArray()))
        val s = Studio(host { _, _ -> run(sliced = whole.copyOf(whole.size / 2)) }, this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.slice()
        kotlinx.coroutines.withTimeoutOrNull(5000) { while (s.state is SliceState.Running) kotlinx.coroutines.delay(10) }
        assertEquals<SliceState>(SliceState.Failed("The sliced file couldn't be read. Slice the plate again."), s.state)
    }

    @Test fun enginesCannotBeChangedWhileBusyOrToAnUnknownOne() = runBlocking {
        val s = Studio(StudioTestHost(), this); s.load().join()
        assertEquals("This engine is not installed.", assertFailsWith<IllegalArgumentException> { s.chooseEngine("nope") }.message)
        s.state = SliceState.Running("x", null)
        assertEquals("Wait for the current operation to finish.", assertFailsWith<IllegalArgumentException> { s.chooseEngine("bambu") }.message)
    }

    @Test fun progressLinesMapToStepsIgnoringCase() {
        assertEquals("Generating walls" to .4f, Studio.progressOf("[info] PERIMETERS done"))
        assertEquals("Packing the file" to .95f, Studio.progressOf("export_3mf"))
        assertNull(Studio.progressOf("hello"))
    }
}
