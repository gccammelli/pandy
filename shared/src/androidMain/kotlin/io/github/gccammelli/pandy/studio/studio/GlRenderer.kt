// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.studio

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import io.github.gccammelli.pandy.studio.gcode.Feature
import io.github.gccammelli.pandy.studio.gcode.GcodeModel
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.sin

/** What the GL thread draws: a copy taken on the UI thread whenever the scene changes. */
class Frame(
    val bed: Bed,
    val objects: List<Pair<Mesh, Mat4>>,
    val colors: List<FloatArray>,
    val selected: Int,
    val preview: GcodeModel?,
    val layerLow: Int,
    val layerHigh: Int,
    val dark: Boolean,
    val outside: Set<Int>,
    /** The sides an object can be laid on, drawn over it. */
    val sides: Pair<Mesh, Mat4>? = null,
)

/** Orbit camera around a target point on the bed; angles in degrees, Z up like the printer. */
class OrbitCamera {
    var yaw = -35f; var pitch = 38f; var distance = 420f
    var target = Vec3(128f, 128f, 0f)
    var width = 1; var height = 1

    fun eye(): Vec3 {
        val p = Math.toRadians(pitch.toDouble()); val y = Math.toRadians(yaw.toDouble())
        return target + Vec3((cos(p) * sin(y)).toFloat(), (-cos(p) * cos(y)).toFloat(), sin(p).toFloat()) * distance
    }

    fun viewProj(): Mat4 = Mat4.perspective(38f, width.toFloat() / height.coerceAtLeast(1), 2f, 6000f) * Mat4.lookAt(eye(), target, Vec3(0f, 0f, 1f))

    /** The ray through a screen point, as (origin, direction). */
    fun ray(sx: Float, sy: Float): Pair<Vec3, Vec3>? {
        val inv = viewProj().inverted() ?: return null
        val nx = 2f * sx / width - 1f; val ny = 1f - 2f * sy / height
        val near = inv.transformPoint(Vec3(nx, ny, -1f)); val far = inv.transformPoint(Vec3(nx, ny, 1f))
        return near to (far - near).normalized()
    }

    /** Where a screen point's ray meets the plane Z = [z]. */
    fun onPlane(sx: Float, sy: Float, z: Float = 0f): Vec3? {
        val (o, d) = ray(sx, sy) ?: return null
        if (kotlin.math.abs(d.z) < 1e-5f) return null
        val t = (z - o.z) / d.z
        return if (t > 0) o + d * t else null
    }

    fun frame(bed: Bed) {
        target = Vec3(bed.centerX, bed.centerY, 0f)
        distance = maxOf(bed.width, bed.depth) * 1.75f
    }
}

class GlRenderer(private val camera: OrbitCamera) : GLSurfaceView.Renderer {
    @Volatile var frame: Frame? = null
    private var meshProgram = 0
    private var lineProgram = 0
    private var tubeProgram = 0
    private val meshCache = HashMap<Mesh, Pair<Int, Int>>() // mesh -> (vbo, vertex count)
    private var previewFor: GcodeModel? = null
    private var previewVbo = 0
    private var tubeVbo = 0; private var tubeIbo = 0
    private var layerStarts = IntArray(0)
    private var bedVbo = 0; private var bedLines = 0; private var bedTris = 0; private var bedFor: Pair<Bed, Boolean>? = null

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        meshProgram = program(MESH_VS, MESH_FS)
        lineProgram = program(LINE_VS, LINE_FS)
        tubeProgram = program(TUBE_VS, TUBE_FS)
        // One tube template shared by every extrusion; the vertex shader places it from each segment's instance data.
        tubeVbo = buffer(TUBE_VERTICES)
        tubeIbo = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, tubeIbo)
        val ib = ByteBuffer.allocateDirect(TUBE_INDICES.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().put(TUBE_INDICES)
        ib.position(0)
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, TUBE_INDICES.size * 2, ib, GL_STATIC_DRAW)
        meshCache.clear(); previewFor = null; bedFor = null
        glEnable(GL_DEPTH_TEST)
        glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        glViewport(0, 0, width, height); camera.width = width; camera.height = height
    }

    override fun onDrawFrame(gl: GL10?) {
        val f = frame
        val bg = if (f?.dark == true) floatArrayOf(.067f, .067f, .067f) else floatArrayOf(.957f, .957f, .957f)
        glClearColor(bg[0], bg[1], bg[2], 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        f ?: return
        val vp = camera.viewProj()
        drawBed(f, vp)
        if (f.preview != null) drawPreview(f, vp) else drawObjects(f, vp)
    }

    private fun drawObjects(f: Frame, vp: Mat4) {
        // Drop meshes no longer on the plate, before new ones need the room.
        val live = (f.objects.map { it.first } + listOfNotNull(f.sides?.first)).toSet()
        meshCache.keys.filter { it !in live }.forEach { m -> glDeleteBuffers(1, intArrayOf(meshCache.remove(m)!!.first), 0) }
        glUseProgram(meshProgram)
        val eye = camera.eye()
        fun draw(mesh: Mesh, model: Mat4, c: FloatArray, selected: Boolean) {
            val (vbo, count) = meshCache.getOrPut(mesh) { upload(mesh) }
            glUniformMatrix4fv(glGetUniformLocation(meshProgram, "uMvp"), 1, false, (vp * model).m, 0)
            glUniformMatrix4fv(glGetUniformLocation(meshProgram, "uModel"), 1, false, model.m, 0)
            glUniform4fv(glGetUniformLocation(meshProgram, "uColor"), 1, c, 0)
            glUniform1f(glGetUniformLocation(meshProgram, "uSelected"), if (selected) 1f else 0f)
            glUniform3f(glGetUniformLocation(meshProgram, "uEye"), eye.x, eye.y, eye.z)
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glEnableVertexAttribArray(0); glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glEnableVertexAttribArray(1); glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            glDrawArrays(GL_TRIANGLES, 0, count)
        }
        f.objects.forEachIndexed { i, (mesh, model) ->
            draw(mesh, model, colorOf(f, i), i == f.selected)
        }
        // Last, as they let the object show through.
        f.sides?.let { (mesh, model) -> draw(mesh, model, SIDES_COLOR, false) }
    }

    /** Red off the plate, else the filament's; grey while its sides are offered, as the blue marking doesn't show on blue. */
    internal fun colorOf(f: Frame, i: Int): FloatArray = when {
        f.sides != null && i == f.selected -> CHOOSING_COLOR
        i in f.outside -> floatArrayOf(.9f, .28f, .3f, 1f)
        else -> f.colors.getOrElse(i) { f.colors.first() }
    }

    /** Hands the mesh to the graphics chip a piece at a time: a big one that just fits in memory must not need it three times over. */
    private fun upload(mesh: Mesh): Pair<Int, Int> {
        val ids = IntArray(1); glGenBuffers(1, ids, 0)
        glBindBuffer(GL_ARRAY_BUFFER, ids[0])
        glBufferData(GL_ARRAY_BUFFER, mesh.triangleCount * TRIANGLE_BYTES, null, GL_STATIC_DRAW)
        val floats = FloatArray(minOf(mesh.triangleCount, PIECE) * TRIANGLE_BYTES / 4)
        val piece = ByteBuffer.allocateDirect(floats.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (first in 0 until mesh.triangleCount step PIECE) {
            val count = minOf(PIECE, mesh.triangleCount - first)
            mesh.flatShaded(first, count, floats)
            piece.clear(); piece.put(floats, 0, count * TRIANGLE_BYTES / 4); piece.position(0)
            glBufferSubData(GL_ARRAY_BUFFER, first * TRIANGLE_BYTES, count * TRIANGLE_BYTES, piece)
        }
        return ids[0] to mesh.triangleCount * 3
    }

    private fun drawBed(f: Frame, vp: Mat4) {
        if (bedFor != f.bed to f.dark) {
            if (bedVbo != 0) glDeleteBuffers(1, intArrayOf(bedVbo), 0)
            val b = f.bed; val v = ArrayList<Float>()
            val plate = if (f.dark) floatArrayOf(.18f, .18f, .19f, 1f) else floatArrayOf(.86f, .86f, .87f, 1f)
            val grid = if (f.dark) floatArrayOf(.27f, .27f, .28f, 1f) else floatArrayOf(.76f, .76f, .78f, 1f)
            val edge = floatArrayOf(.68f, 0f, .43f, 1f)
            fun put(x: Float, y: Float, z: Float, c: FloatArray) { v += x; v += y; v += z; v += c[0]; v += c[1]; v += c[2]; v += c[3] }
            val x0 = b.originX; val y0 = b.originY; val x1 = x0 + b.width; val y1 = y0 + b.depth
            var tris = 0
            // The printer's own plate (rounded corners, handle), a shade darker, just under the printable area.
            b.plate?.let { m ->
                val rim = if (f.dark) floatArrayOf(.13f, .13f, .14f, 1f) else floatArrayOf(.72f, .72f, .74f, 1f)
                for (i in m.indices) put(m.positions[i * 3], m.positions[i * 3 + 1], minOf(m.positions[i * 3 + 2], 0f) - 0.12f, rim)
                tris += m.indices.size
            }
            listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y0, x1 to y1, x0 to y1).forEach { (x, y) -> put(x, y, -0.05f, plate) }
            tris += 6
            // The no-go zone, shaded (objects on it turn red like ones off the plate).
            val zone = b.exclude
            if (zone.size >= 3) {
                val shade = if (f.dark) floatArrayOf(.32f, .16f, .18f, 1f) else floatArrayOf(.93f, .78f, .8f, 1f)
                for (i in 1 until zone.size - 1) listOf(zone[0], zone[i], zone[i + 1]).forEach { (x, y) -> put(x, y, 0.01f, shade) }
                tris += (zone.size - 2) * 3
            }
            bedTris = tris
            var n = 0
            var gx = x0 + 10f; while (gx < x1) { put(gx, y0, 0f, grid); put(gx, y1, 0f, grid); n += 2; gx += 10f }
            var gy = y0 + 10f; while (gy < y1) { put(x0, gy, 0f, grid); put(x1, gy, 0f, grid); n += 2; gy += 10f }
            listOf(x0 to y0, x1 to y0, x1 to y0, x1 to y1, x1 to y1, x0 to y1, x0 to y1, x0 to y0).forEach { (x, y) -> put(x, y, 0.02f, edge); n++ }
            if (zone.size >= 3) zone.indices.forEach { i -> listOf(zone[i], zone[(i + 1) % zone.size]).forEach { (x, y) -> put(x, y, 0.03f, edge); n++ } }
            bedLines = n
            bedVbo = buffer(v.toFloatArray()); bedFor = f.bed to f.dark
        }
        glUseProgram(lineProgram)
        glUniformMatrix4fv(glGetUniformLocation(lineProgram, "uMvp"), 1, false, vp.m, 0)
        glBindBuffer(GL_ARRAY_BUFFER, bedVbo)
        glEnableVertexAttribArray(0); glVertexAttribPointer(0, 3, GL_FLOAT, false, 28, 0)
        glEnableVertexAttribArray(1); glVertexAttribPointer(1, 4, GL_FLOAT, false, 28, 12)
        glDrawArrays(GL_TRIANGLES, 0, bedTris)
        glLineWidth(1.5f)
        glDrawArrays(GL_LINES, bedTris, bedLines)
    }

    /**
     * The sliced toolpaths as solid extrusions, like Bambu Studio's preview: every segment is an elliptical tube as wide
     * as its line width and as tall as its layer, with rounded ends so corners close. One instance per segment
     * ([INSTANCE_BYTES] each: start, end, width, height, colour), so a big print costs no more memory than plain lines.
     */
    private fun drawPreview(f: Frame, vp: Mat4) {
        val model = f.preview!!
        if (previewFor !== model) {
            if (previewVbo != 0) glDeleteBuffers(1, intArrayOf(previewVbo), 0)
            val data = previewInstances(model)
            layerStarts = IntArray(model.layers.size + 1)
            model.layers.forEachIndexed { li, layer -> layerStarts[li + 1] = layerStarts[li] + layer.features.size }
            val ids = IntArray(1); glGenBuffers(1, ids, 0)
            glBindBuffer(GL_ARRAY_BUFFER, ids[0])
            glBufferData(GL_ARRAY_BUFFER, data.capacity(), data, GL_STATIC_DRAW)
            previewVbo = ids[0]; previewFor = model
        }
        val lo = (f.layerLow - 1).coerceIn(0, model.layers.size)
        val hi = f.layerHigh.coerceIn(lo, model.layers.size)
        val count = layerStarts[hi] - layerStarts[lo]
        if (count <= 0) return
        val eye = camera.eye()
        glUseProgram(tubeProgram)
        glUniformMatrix4fv(glGetUniformLocation(tubeProgram, "uMvp"), 1, false, vp.m, 0)
        glUniform3f(glGetUniformLocation(tubeProgram, "uEye"), eye.x, eye.y, eye.z)
        glBindBuffer(GL_ARRAY_BUFFER, tubeVbo)
        glEnableVertexAttribArray(0); glVertexAttribPointer(0, 4, GL_FLOAT, false, 16, 0)
        glDisableVertexAttribArray(1)
        // GLES 3.0 has no base instance, so the visible layer range starts by offsetting the instance attributes.
        // The buffer holds the top layer first (see previewInstances), so layers lo until hi end at total - starts[lo].
        val base = (layerStarts[model.layers.size] - layerStarts[hi]) * INSTANCE_BYTES
        glBindBuffer(GL_ARRAY_BUFFER, previewVbo)
        for (a in 2..5) { glEnableVertexAttribArray(a); glVertexAttribDivisor(a, 1) }
        glVertexAttribPointer(2, 3, GL_FLOAT, false, INSTANCE_BYTES, base)
        glVertexAttribPointer(3, 3, GL_FLOAT, false, INSTANCE_BYTES, base + 12)
        glVertexAttribPointer(4, 2, GL_FLOAT, false, INSTANCE_BYTES, base + 24)
        glVertexAttribPointer(5, 4, GL_UNSIGNED_BYTE, true, INSTANCE_BYTES, base + 32)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, tubeIbo)
        // The beads are opaque and closed: skip blending and the hidden half of every tube.
        glDisable(GL_BLEND); glEnable(GL_CULL_FACE); glCullFace(GL_BACK)
        glDrawElementsInstanced(GL_TRIANGLES, TUBE_INDICES.size, GL_UNSIGNED_SHORT, 0, count)
        glDisable(GL_CULL_FACE); glEnable(GL_BLEND)
        for (a in 2..5) { glVertexAttribDivisor(a, 0); glDisableVertexAttribArray(a) }
        glEnableVertexAttribArray(1)
    }

    private fun buffer(data: FloatArray): Int {
        val ids = IntArray(1); glGenBuffers(1, ids, 0)
        glBindBuffer(GL_ARRAY_BUFFER, ids[0])
        val fb: FloatBuffer = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(data)
        fb.position(0)
        glBufferData(GL_ARRAY_BUFFER, data.size * 4, fb, GL_STATIC_DRAW)
        return ids[0]
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = glCreateShader(type).also {
            glShaderSource(it, src); glCompileShader(it)
            val ok = IntArray(1); glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) android.util.Log.e("PandyStudio", "Shader failed: " + glGetShaderInfoLog(it))
        }
        return glCreateProgram().also { p ->
            glAttachShader(p, shader(GL_VERTEX_SHADER, vs)); glAttachShader(p, shader(GL_FRAGMENT_SHADER, fs))
            glBindAttribLocation(p, 0, "aPos"); glBindAttribLocation(p, 1, "aAttr"); glLinkProgram(p)
        }
    }

    companion object {
        /** A triangle's three corners, each a position and a normal. */
        private const val TRIANGLE_BYTES = 3 * 6 * 4
        /** Triangles in one piece of a mesh on its way to the graphics chip. */
        private const val PIECE = 8192
        /** Bytes per extrusion instance: start xyz, end xyz, width and height (floats), then RGBA as bytes. */
        const val INSTANCE_BYTES = 36
        private val CHOOSING_COLOR = floatArrayOf(.62f, .62f, .62f, 1f)
        /** The sides an object can be laid on: a see-through blue, unlike the filaments' usual colours and the red of an object off the plate. */
        private val SIDES_COLOR = floatArrayOf(.25f, .62f, 1f, .75f)
        /**
         * Points around the tube's cross-section. Six gives the bead a flat top and smooth shading; every extra side
         * costs two vertices per segment, which is what limits a big print on a phone GPU.
         */
        const val TUBE_SIDES = 6

        /**
         * The tube template: per vertex (along 0..1, cos, sin, cap). A ring of
         * [TUBE_SIDES] points at each end, then a tip beyond each end that rounds the joint with the next segment.
         */
        val TUBE_VERTICES: FloatArray = buildList {
            for (end in 0..1) for (i in 0 until TUBE_SIDES) {
                val a = 2.0 * Math.PI * i / TUBE_SIDES
                addAll(listOf(end.toFloat(), cos(a).toFloat(), sin(a).toFloat(), 0f))
            }
            addAll(listOf(0f, 0f, 0f, -1f)) // tip behind the start
            addAll(listOf(1f, 0f, 0f, 1f)) // tip past the end
        }.toFloatArray()

        val TUBE_INDICES: ShortArray = buildList {
            val n = TUBE_SIDES; val startTip = 2 * n; val endTip = 2 * n + 1
            for (i in 0 until n) {
                val j = (i + 1) % n
                // Counter-clockwise seen from outside, so the back faces can be culled.
                addAll(listOf(i, n + j, j, i, n + i, n + j)) // side
                addAll(listOf(startTip, i, j)) // start cap
                addAll(listOf(endTip, n + j, n + i)) // end cap
            }
        }.map { it.toShort() }.toShortArray()

        /**
         * Packs every layer's segments into instances, top layer first: seen from above the nearest beads are drawn
         * first, so the depth test skips the hidden ones below instead of shading them and painting over them.
         */
        fun previewInstances(model: GcodeModel): ByteBuffer {
            val total = model.layers.sumOf { it.features.size }
            val out = ByteBuffer.allocateDirect(maxOf(total, 1) * INSTANCE_BYTES).order(ByteOrder.nativeOrder())
            val fallback = (model.nozzleDiameter ?: 0.4f) * 1.05f
            for (layer in model.layers.asReversed()) {
                for (s in 0 until layer.features.size) {
                    for (k in 0..5) out.putFloat(layer.segments[s * 6 + k])
                    val feature = layer.features[s].toInt().coerceIn(0, FEATURE_COLORS.size - 1)
                    val travel = feature == Feature.TRAVEL.ordinal
                    val w = layer.widths.getOrElse(s) { 0f }.takeIf { it > 0f } ?: fallback
                    out.putFloat(if (travel) 0.08f else w); out.putFloat(if (travel) 0.08f else layer.height.takeIf { it > 0f } ?: 0.2f)
                    FEATURE_COLORS[feature].forEach { out.put((it * 255f + .5f).toInt().coerceIn(0, 255).toByte()) }
                }
            }
            out.position(0)
            return out
        }


        /** The slicers' preview colour for each feature, in [Feature] order. */
        val FEATURE_COLORS: List<FloatArray> = Feature.entries.map { hex(it.color) }

        fun hex(s: String): FloatArray {
            val v = s.removePrefix("#").take(6).toLongOrNull(16) ?: 0xE0409C
            return floatArrayOf(((v shr 16) and 255) / 255f, ((v shr 8) and 255) / 255f, (v and 255) / 255f, 1f)
        }

        private const val MESH_VS = """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec3 aAttr;
            uniform mat4 uMvp; uniform mat4 uModel;
            out vec3 vNormal; out vec3 vWorld;
            void main() { gl_Position = uMvp * vec4(aPos, 1.0); vNormal = mat3(uModel) * aAttr; vWorld = (uModel * vec4(aPos, 1.0)).xyz; }"""
        private const val MESH_FS = """#version 300 es
            precision mediump float;
            in vec3 vNormal; in vec3 vWorld; uniform vec4 uColor; uniform float uSelected; uniform vec3 uEye;
            out vec4 color;
            void main() {
                vec3 n = normalize(vNormal); vec3 v = normalize(uEye - vWorld);
                float key = max(dot(n, normalize(vec3(-0.4, -0.6, 0.9))), 0.0);
                float fill = max(dot(n, normalize(vec3(0.7, 0.4, 0.3))), 0.0) * 0.35;
                float sky = 0.5 + 0.5 * n.z;
                vec3 base = uColor.rgb * (0.30 + 0.55 * key + fill + 0.15 * sky);
                float rim = pow(1.0 - max(dot(n, v), 0.0), 3.0);
                base += uSelected * (vec3(1.0, 0.85, 0.95) * rim * 0.9 + vec3(0.06));
                color = vec4(base, uColor.a);
            }"""
        /**
         * Places the tube template along one segment: the cross-section is an ellipse width x height whose top sits at
         * the nozzle's Z, so the extrusion fills the layer below the move like the real bead.
         */
        private const val TUBE_VS = """#version 300 es
            layout(location=0) in vec4 aCorner;
            layout(location=2) in vec3 aStart; layout(location=3) in vec3 aEnd; layout(location=4) in vec2 aSize; layout(location=5) in vec4 aColor;
            uniform mat4 uMvp;
            out vec3 vNormal; out vec3 vWorld; out vec4 vColor;
            void main() {
                vec3 d = aEnd - aStart; float len = max(length(d), 1e-5); vec3 dir = d / len;
                vec3 side = cross(dir, vec3(0.0, 0.0, 1.0));
                side = length(side) < 1e-4 ? vec3(1.0, 0.0, 0.0) : normalize(side);
                vec3 up = cross(side, dir);
                float hw = aSize.x * 0.5; float hh = aSize.y * 0.5;
                vec3 centre = mix(aStart, aEnd, aCorner.x) - vec3(0.0, 0.0, hh);
                vec3 pos; vec3 n;
                if (aCorner.w != 0.0) {
                    pos = centre + dir * aCorner.w * hw; n = dir * aCorner.w;
                } else {
                    pos = centre + side * aCorner.y * hw + up * aCorner.z * hh;
                    n = normalize(side * aCorner.y / hw + up * aCorner.z / hh);
                }
                gl_Position = uMvp * vec4(pos, 1.0); vNormal = n; vWorld = pos; vColor = aColor;
            }"""
        /** The mesh shader's lighting, with each extrusion's own feature colour. */
        private const val TUBE_FS = """#version 300 es
            precision mediump float;
            in vec3 vNormal; in vec3 vWorld; in vec4 vColor; uniform vec3 uEye;
            out vec4 color;
            void main() {
                vec3 n = normalize(vNormal);
                float key = max(dot(n, normalize(vec3(-0.4, -0.6, 0.9))), 0.0);
                float fill = max(dot(n, normalize(vec3(0.7, 0.4, 0.3))), 0.0) * 0.35;
                float sky = 0.5 + 0.5 * n.z;
                color = vec4(vColor.rgb * (0.30 + 0.55 * key + fill + 0.15 * sky), 1.0);
            }"""
        private const val LINE_VS = """#version 300 es
            layout(location=0) in vec3 aPos; layout(location=1) in vec4 aAttr; uniform mat4 uMvp; out vec4 vColor;
            void main() { gl_Position = uMvp * vec4(aPos, 1.0); vColor = aAttr; }"""
        private const val LINE_FS = """#version 300 es
            precision mediump float; in vec4 vColor; out vec4 color; void main() { color = vColor; }"""
    }
}
