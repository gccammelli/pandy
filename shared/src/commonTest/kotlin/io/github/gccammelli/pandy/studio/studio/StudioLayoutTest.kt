// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import io.github.gccammelli.pandy.studio.Platform
import io.github.gccammelli.pandy.studio.io.Zip
import io.github.gccammelli.pandy.studio.model.Shapes
import io.github.gccammelli.pandy.studio.slicer.PlateLayout
import io.github.gccammelli.pandy.studio.slicer.SliceJob
import io.github.gccammelli.pandy.studio.slicer.SliceOutcome
import io.github.gccammelli.pandy.studio.slicer.SliceRun
import io.github.gccammelli.pandy.studio.ui.StudioTestHost
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A slicer plugin that rearranges the plate (up to 0.1.8): the user is told, and can still print what the preview shows. */
class StudioLayoutTest {
    /** Slices a 10 mm cube standing at (60, 60) into a file that lists it [shift] mm further right. */
    private fun warnings(shift: Int): List<String> = runBlocking {
        val host = object : Platform by StudioTestHost() {
            override suspend fun slice(job: SliceJob, onLog: (String) -> Unit): SliceRun {
                val plate = """{"bbox_objects":[{"id":1,"name":"cube","bbox":[${55 + shift},55,${65 + shift},65]}]}"""
                return SliceRun(SliceOutcome(0, "Success."), 0, Zip.write(listOf("Metadata/plate_1.json" to plate.encodeToByteArray())), 1, emptyList(), null, listOf("other"))
            }
        }
        val s = Studio(host, this); s.load().join()
        s.addSample("cube", Shapes.box(10f, 10f, 10f))
        s.scene.objects.single().let { it.x = 60f; it.y = 60f }
        s.scene.touch(); s.invalidate()
        s.slice(); while (s.state is SliceState.Running) yield()
        assertIs<SliceState.Done>(s.state).run.warnings
    }

    @Test fun aPlateSlicedAsDrawnHasNothingToAdd() = assertEquals(listOf("other"), warnings(0))
    @Test fun aMovedObjectIsReportedFirst() = assertEquals(listOf(PlateLayout.MOVED, "other"), warnings(68))
}
