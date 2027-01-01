// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.gccammelli.pandy.studio.model.Axis
import io.github.gccammelli.pandy.studio.model.D3
import io.github.gccammelli.pandy.studio.model.Hull
import io.github.gccammelli.pandy.studio.model.Orient
import io.github.gccammelli.pandy.studio.model.Rotation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Turns the plate's objects: by an angle, onto a side, or the way that prints best. What takes a while on a big model is
 * worked out off the main thread; until it is done nothing on the plate changes, and [cancel] leaves it all as it was.
 */
class Orienter(private val studio: Studio, private val scope: CoroutineScope) {
    private val scene get() = studio.scene
    /** What is being worked out, for the screen; null when nothing is. */
    var busy by mutableStateOf<String?>(null); private set
    private var job: Job? = null
    /** What it said last: gone when it starts again, unlike what others said. */
    private var said: String? = null
    private fun say(what: String) { said = what; studio.notice = what }

    /** Stops what is being worked out, and choosing a side. */
    fun cancel() { job?.cancel(); job = null; busy = null; scene.offerSides(null) }

    /** Turns object [id], from how it stood at [from], by [degrees] about one of the bed's axes. */
    fun turn(id: Long, axis: Axis, degrees: Float, from: Rotation? = null) {
        if (studio.state is SliceState.Running) return
        val o = scene.objects.firstOrNull { it.id == id } ?: return
        o.rotation = Rotation.about(axis, degrees.toDouble()) * (from ?: o.rotation)
        changed()
    }

    /** Works out the sides object [id] can stand on and shows them; a tap on one ([Scene.tapSide]) lays the object on it. */
    fun offerSides(id: Long) {
        val o = scene.objects.firstOrNull { it.id == id } ?: return
        run("Finding its flat sides") {
            val sides = hull(o)?.let { withContext(Dispatchers.Default) { it.sides() } }.orEmpty()
            if (scene.selected != id || studio.state is SliceState.Running) return@run
            if (sides.isEmpty()) say("${o.name} has no flat side to lie on. Turn it by hand instead.")
            else scene.offerSides(OfferedSides(o, sides) { lay(o, it.normal) })
        }
    }

    /** Lays [o] on the side that faces [normal] (in its mesh's coordinates). */
    private fun lay(o: PlateObject, normal: D3) {
        scene.offerSides(null)
        o.face(Orient.scaled(normal, o.scale)); changed()
    }

    /** Turns object [id], or every object of the plate being edited, the way it prints best; the plate is then arranged if objects may no longer fit where they stood. */
    fun auto(id: Long? = null) {
        val targets = scene.objects.filter { id == null || it.id == id }.ifEmpty { return }
        val plate = scene.plates[scene.current]
        // What each object is like now: one that is turned or resized while this works keeps what was done to it.
        fun shape(o: PlateObject) = listOf(o.rotX, o.rotY, o.rotZ, o.scale)
        val before = targets.map(::shape)
        run(if (targets.size == 1) "Finding the best way up" else "Finding the best way up for ${targets.size} objects") {
            val angle = studio.supportAngle()
            // Copies of one model that stand alike need working out only once.
            val found = HashMap<List<Any>, List<D3>>()
            val ways = targets.map { o ->
                val now = o.rotation.inverse() * D3.DOWN; val scale = o.scale
                found.getOrPut(listOf(o.mesh, now, scale)) {
                    val hull = hull(o) ?: return@getOrPut emptyList()
                    listOfNotNull(withContext(Dispatchers.Default) { Orient.best(o.mesh, scale, now, angle, hull) { ensureActive() } })
                }.firstOrNull()
            }
            if (studio.state is SliceState.Running) return@run
            // The plate itself, not its number: once it is removed, the next one takes that.
            if (id == null && scene.plates.getOrNull(scene.current) !== plate) { say("Auto orient stopped, because you went to another plate."); return@run }
            // An object moved to another plate meanwhile is no longer part of "the whole plate"; one asked for by name still counts.
            val wanted = if (id == null) plate.objects else scene.allObjects
            val untouched = targets.indices.filter { targets[it] in wanted && shape(targets[it]) == before[it] }
            val turned = untouched.mapNotNull { i -> ways[i]?.let { targets[i] to it } }
            turned.forEach { (o, down) -> o.face(down) }
            // The whole plate is arranged even when nothing had to turn: that is what was asked for. A single object
            // stays where it is, unless it no longer fits there: turned on request, it makes the plate be arranged too.
            val out = scene.outside()
            val arranged = if (id == null) scene.objects.size > 1 || out.isNotEmpty() else turned.any { it.first in out }
            if (arranged) studio.arrange()
            if (arranged && id != null && scene.objects.size > 1) say("Arranged the plate, because ${targets[0].name} no longer fit where it stood.")
            if (turned.isNotEmpty() || arranged) changed()
            if (turned.isEmpty() && untouched.size == targets.size)
                say(if (targets.size == 1) "${targets[0].name} already stands the way it prints best." else "Every object already stands the way it prints best.")
        }
    }

    private suspend fun hull(o: PlateObject): Hull? {
        o.hull?.let { return it.hull }
        val hull = withContext(Dispatchers.Default) { Hull.of(o.mesh) { ensureActive() } }
        o.hull = PlateObject.Known(hull)
        return hull
    }

    private fun run(what: String, work: suspend () -> Unit) {
        if (studio.state is SliceState.Running) return
        cancel(); busy = what; if (studio.notice == said) studio.notice = null
        val mine = scope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { work() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Throwable) { say("This model is too big to work that out here. Turn it by hand instead.") } // out of memory
            busy = null; job = null
        }
        job = mine; mine.start()
    }

    private fun changed() { scene.touch(); studio.invalidate() }
}
