// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.studio.layers.LayerHeights
import io.github.gccammelli.pandy.studio.layers.LayerPlanner
import io.github.gccammelli.pandy.studio.model.Mat4
import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Vec3
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.floor

/**
 * A named mesh placement in a 3MF scene, with its layer heights (uniform unless the file or the editor set them).
 * [filament]: the plate's filament it is printed with (0 is the first).
 * [helpers]: the parts of the file's object that aren't solid and so aren't in [mesh].
 */
data class SceneObject(val name: String, val mesh: Mesh, val transform: Mat4, val layers: LayerHeights = LayerHeights.UNIFORM, val filament: Int = 0,
                       val helpers: HelperParts = HelperParts.NONE)

/** Reads common 3MF package layouts and writes a deterministic plain project. */
object ThreeMf {
    private const val ROOT = "3D/3dmodel.model"
    /** [packed]: the numbers of a "vertices" or "triangles" element, whose own children are not kept as nodes. */
    private class Node(val name: String, val attrs: Map<String,String>, val packed: Packed? = null) { val children = ArrayList<Node>(if (packed == null) 4 else 0) }

    /**
     * The three numbers of each vertex or triangle, packed as the file is read. A mesh has hundreds of thousands of
     * them: a [Node] for each took over 1 GB for a 17 MB project, more than any phone gives an app.
     */
    private sealed class Packed(val element: String, val keys: List<String>) {
        var count = 0; protected set
        /** Where the first value that is missing or no number was, or -1: only an object that is used is refused for it. */
        var bad = -1; private set
        fun add(values: Array<String?>) { for (v in values) { if (!put(v) && bad < 0) bad = count; count++ } }
        /** Stores a value at [count]; false when it isn't a valid one. */
        protected abstract fun put(value: String?): Boolean
        /** Gives back the room that wasn't needed. */
        abstract fun trim()

        class Vertices : Packed("vertex", listOf("x", "y", "z")) {
            var values = FloatArray(0); private set
            override fun put(value: String?): Boolean {
                if (count == values.size) values = values.copyOf(maxOf(12, count * 2))
                val v = value?.toFloatOrNull()?.takeIf { it.isFinite() } ?: return false
                values[count] = v; return true
            }
            override fun trim() { if (values.size != count) values = values.copyOf(count) }
        }

        class Triangles : Packed("triangle", listOf("v1", "v2", "v3")) {
            var values = IntArray(0); private set
            override fun put(value: String?): Boolean {
                if (count == values.size) values = values.copyOf(maxOf(12, count * 2))
                values[count] = value?.toIntOrNull() ?: return false
                return true
            }
            override fun trim() { if (values.size != count) values = values.copyOf(count) }
        }

        companion object {
            fun of(element: String): Packed? = when (element) { "vertices" -> Vertices(); "triangles" -> Triangles(); else -> null }
        }
    }
    private data class Model(val unit: Float, val objects: Map<String,Node>, val root: Node)

    /**
     * The build's objects; [only]: just these (object id, instance number) build items, one plate of a project. An
     * object's instances are its build items in order.
     */
    fun read(bytes: ByteArray, only: Set<Pair<String, Int>>? = null, onStep: () -> Unit = {}): List<SceneObject> = readBuild(bytes, only, onStep).map { it.second }

    /**
     * The build's objects, each with its (object id, instance number): a project's plates name them so. [onStep] is
     * called every few thousand XML tags: a big file takes long, and throwing from there stops the reading.
     */
    fun readBuild(bytes: ByteArray, only: Set<Pair<String, Int>>? = null, onStep: () -> Unit = {}): List<Pair<Pair<String, Int>, SceneObject>> =
        readBuild(zip { Zip.open(bytes, onStep) }, only, onStep)

    private fun <T> zip(read:()->T):T=try { read() } catch(e: CancellationException) { throw e } catch(e: Exception) { throw IllegalArgumentException("Invalid 3MF ZIP: ${e.message}",e) }

    /** As above, from an archive that is open already. */
    fun readBuild(archive: ZipArchive, only: Set<Pair<String, Int>>? = null, onStep: () -> Unit = {}): List<Pair<Pair<String, Int>, SceneObject>> {
        val names=archive.names
        val primary=rootModel(archive)
        // One model document is unpacked at a time, and only its packed numbers stay: a project has one for every object.
        fun parse(entry:String):Model = parseModel(zip { archive.read(entry)!! }.decodeToString(), onStep)
        val types=partTypes(archive,onStep)
        val split=if(types.isEmpty()) emptySet() else splitCopies(zip { archive.read(primary)!! })
        val rootModel=parse(primary)
        for(id in types.keys) require(id in rootModel.objects) { "The part settings of this project name an object it doesn't have." }
        val docs=hashMapOf(primary to rootModel)
        fun document(path:String):Model? = docs[path] ?: if(path in names) parse(path).also { docs[path]=it } else null
        val result=ArrayList<Pair<Pair<String,Int>,SceneObject>>();val builds=rootModel.root.child("build")?.children.orEmpty().filter { it.name.local()=="item" }
        var number=1; val seen=HashMap<String,Int>()
        val layers=LayerFiles.read(zip { archive.read(LayerFiles::isLayerFile) }, rootModel.objects.keys.toList())
        for(item in builds) {
            val objectId=idOf(item.attrs["objectid"] ?: throw IllegalArgumentException("3MF build item has no objectid"))
            val instance=seen.getOrElse(objectId) { 0 }; seen[objectId]=instance+1
            if(only!=null&&(objectId to instance) !in only) continue
            val node=rootModel.objects[objectId] ?: throw IllegalArgumentException("3MF object $objectId was not found")
            val (mesh,own)=solidMesh(node,rootModel,::document,types)
            val helpers=if(!own.isEmpty && objectId in split) own.copy(lostInPrint=own.kinds) else own
            val transform=parseTransform(item.attrs["transform"])
            val scaled=scaleMesh(mesh,rootModel.unit)
            val mmTransform=Mat4.translation(transform.m[12]*rootModel.unit,transform.m[13]*rootModel.unit,transform.m[14]*rootModel.unit) * Mat4(floatArrayOf(transform.m[0],transform.m[1],transform.m[2],0f,transform.m[4],transform.m[5],transform.m[6],0f,transform.m[8],transform.m[9],transform.m[10],0f,0f,0f,0f,1f))
            result.add((objectId to instance) to SceneObject(node.attrs["name"] ?: "Object $number",scaled,mmTransform,layers[objectId] ?: LayerHeights.UNIFORM,helpers=helpers));number++
        }
        return result
    }

    /**
     * A mesh an object is made of: the [node] that has it, [depth] components down, and [place], which takes it to the
     * object. [within]: the objects from the outermost down to this one.
     */
    private class Part(val node: Node, val depth: Int, val within: List<Node>, val place: (Mesh) -> Mesh) {
        val id = idOf(node.attrs["id"])
        val triangles get() = (node.child("mesh")?.child("triangles")?.packed?.count ?: 0) / 3
    }

    /** The meshes of an object's components, however deep, in document order, or its own: the slicers ignore that of an object with components. */
    private fun parts(node: Node, model: Model, document: (String) -> Model?, visiting: MutableSet<Node> = HashSet(), depth: Int = 0, above: List<Node> = emptyList(), place: (Mesh) -> Mesh = { it }): List<Part> {
        require(visiting.add(node)) { "Cyclic 3MF object components" }
        // Bambu Studio and OrcaSlicer refuse a file that uses any other: supports and surfaces aren't solid either.
        require(node.attrs["type"].orEmpty() in setOf("", "model", "other")) { "This file has an object of type ${node.attrs["type"]}, which can't be printed as a model." }
        val parts = ArrayList<Part>()
        val within = above + node
        val components = node.children.filter { it.name.local() == "components" }.flatMap { it.children }.filter { it.name.local() == "component" }
        if (components.isEmpty() && node.child("mesh") != null) parts += Part(node, depth, within, place)
        for (c in components) {
            val id = c.attrs["objectid"] ?: throw IllegalArgumentException("3MF component has no objectid")
            val path = c.attrs.entries.firstOrNull { it.key.substringAfter(':') == "path" }?.value
            val refModel = if (path == null) model else document(normalizePath(path)) ?: throw IllegalArgumentException("3MF component model not found: $path")
            val ref = refModel.objects[idOf(id)] ?: throw IllegalArgumentException("3MF component object $id was not found")
            val transform = parseTransform(c.attrs["transform"])
            parts += parts(ref, refModel, document, visiting, depth + 1, within) { place(scaleMesh(it, refModel.unit / model.unit).transformed(transform)) }
        }
        visiting.remove(node)
        return parts
    }

    /** The object's solid parts as one mesh, and what its other parts were. [types]: what its slicer says each part is, by object. */
    private fun solidMesh(node: Node, model: Model, document: (String) -> Model?, types: Map<String, PartTypes>): Pair<Mesh, HelperParts> {
        val parts = parts(node, model, document)
        val own = types[idOf(node.attrs["id"])] ?: PartTypes()
        // A type is only of use for an object as a whole: one inside another would go unnoticed, by the slicers too.
        for (part in parts) for (inner in part.within.drop(1)) idOf(inner.attrs["id"]).let { require(it !in types || model.objects[it] !== inner) { UNCLEAR } }
        // The slicers go through the components level by level, passing over empty ones, and look for each at the same
        // place in the list of types first: two model files can each have a part 1.
        val listed = if (own.parts.isEmpty()) emptyMap() else
            parts.filter { it.triangles > 0 }.sortedBy { it.depth }.withIndex().associate { (i, part) -> part to i }
        val ids = parts.mapTo(HashSet()) { it.id }
        require(own.parts.all { (id, type) -> type == null || id in ids }) { UNCLEAR }
        val helpers = own.ranges.filter { it.second != null }
        if (helpers.isNotEmpty()) {
            val count = parts.singleOrNull()?.takeIf { it.node === node }?.triangles ?: throw IllegalArgumentException(UNCLEAR)
            // One after the other, over the whole mesh: PrusaSlicer drops triangles that are in none.
            val end = own.ranges.map { it.first }.sortedBy { it.first }.fold(0) { next, r -> require(r.first == next && r.last in next until count) { UNCLEAR }; r.last + 1 }
            require(end == count) { UNCLEAR }
        }
        var left = HelperParts(helpers.mapNotNullTo(HashSet()) { it.second }, lostInPrint = own.lostInPrint)
        val meshes = parts.mapNotNull { part ->
            val kind = listed[part]?.let { own.kind(it, part.id) }
            if (kind != null) { left += HelperParts(setOf(kind)); null }
            else part.place(parseMesh(part.node.child("mesh")!!).without(helpers.map { it.first }))
        }
        return (meshes.singleOrNull() ?: Mesh.merged(meshes)) to left
    }

    /** Stands for an id that wasn't read to its end. No number. */
    private const val TOO_LONG = "&"
    private const val UNCLEAR = "This project has parts that may not be solid, and it isn't clear which. Save it again with the slicer it was made with."

    /**
     * What an object's parts are; null: solid. [parts]: each part's id and type, as Bambu Studio and OrcaSlicer write
     * them. [ranges]: PrusaSlicer's parts, which are triangles of the object's own mesh. [lostInPrint]: as in [HelperParts].
     */
    private class PartTypes(val parts: List<Pair<String, PartKind?>> = emptyList(), val ranges: List<Pair<IntRange, PartKind?>> = emptyList(), val lostInPrint: Set<PartKind> = emptySet()) {
        private val byId = parts.reversed().toMap() // of several with one id, the first
        fun kind(index: Int, id: String): PartKind? = parts.getOrNull(index)?.takeIf { it.first == id }.let { if (it != null) it.second else byId[id] }
    }

    /** An id as the slicers read it: the number it starts with. They take one without for 0, and here it stays as it is. */
    internal fun idOf(id: String?): String = id.orEmpty().let { t -> Regex("""[+-]?\d+""").matchAt(t, 0)?.value?.toIntOrNull()?.toString() ?: t }

    private fun isNumber(id: String) = id.toIntOrNull() != null

    /** The text of the settings file [name], however its name is written; null when there is none. One that can't be read throws. */
    internal fun settings(archive: ZipArchive, name: String): String? {
        val files = archive.names.filter { "/$it".replace('\\', '/').endsWith("/" + name.substringAfterLast('/'), ignoreCase = true) }
        require(files.size < 2) { "This project has two files named $name." }
        // The slicers would miss it there, and take every part for solid.
        require(files.all { it.replace('\\', '/').equals(name, ignoreCase = true) }) { "This project's $name is in the wrong place." }
        val file = files.firstOrNull() ?: return null
        // The biggest of thousands of real ones had 145 KB.
        require(archive.size(file)!! <= 4 shl 20) { "This project's $name is too big." }
        val text = zip { archive.read(file)!! }.decodeToString()
        // UTF-16 and texts with abbreviations of their own, which no slicer writes.
        require('\u0000' !in text && "<!ENTITY" !in text) { "This project's $name can't be read." }
        return text.takeIf { it.isNotBlank() }
    }

    /** Stands for the objects whose ids aren't clear in [helperParts]: they can be on any plate. No file has such an id. */
    const val ANY_OBJECT = "\u0000"

    /** The helper parts of each object (by its id) that is printed and has any, without reading the meshes. */
    fun helperParts(archive: ZipArchive, onStep: () -> Unit): Map<String, HelperParts> {
        val types = partTypes(archive, onStep)
        if (types.isEmpty()) return emptyMap()
        val name = rootModel(archive); val model = zip { archive.read(name)!! }
        // The slicers go by this file to find the root model, whatever its case. With several, which no slicer writes, it isn't clear which one they take.
        val links = HashSet<String>()
        fun collect(n: Node) { if (n.attrs["Type"]?.endsWith("3dmodel") == true) links += n.attrs["Target"].orEmpty().trimStart('/'); n.children.forEach(::collect) }
        settings(archive, "_rels/.rels")?.let { collect(parseSettings(it, "_rels/.rels", onStep)) }
        require(links.all { it.equals(name, ignoreCase = true) } && archive.names.count { it.replace('\\', '/').equals(name, ignoreCase = true) } < 2) { "It isn't clear which model of this project is printed." }
        val split = splitCopies(model); val ids = (idsIn(model, "id") + idsIn(model, "objectid")).toSet()
        // The slicers read an id that isn't a number as 0, and may find other parts by it than the file means, or none. In
        // UTF-16, which no slicer writes, none is found here.
        val clear = ids.all(::isNumber) && model.take(2).none { it.toInt() in -2..0 }
        val result = HashMap<String, HelperParts>()
        for ((id, t) in types) {
            val kinds = (t.parts + t.ranges).mapNotNullTo(HashSet()) { it.second }
            if (!clear || !isNumber(id)) result[ANY_OBJECT] = (result[ANY_OBJECT] ?: HelperParts.NONE) + HelperParts(kinds, kinds)
            // An object that isn't in the file prints nothing.
            else if (id in ids || links.isEmpty() && name != ROOT) result[id] = HelperParts(kinds, if (id in split) kinds else t.lostInPrint)
        }
        return result
    }

    private fun rootModel(archive: ZipArchive): String = ROOT.takeIf { it in archive.names } ?: archive.names.firstOrNull { it.endsWith(".model") }
        ?: throw IllegalArgumentException("3MF archive has no model document")

    private fun parseSettings(text: String, file: String, onStep: () -> Unit): Node =
        // Slicers write four levels. Without a limit, a small file with thousands could keep the app busy for minutes.
        try { parseXml(text, onStep, levels = 5) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("This project's $file can't be read.", e) }

    /** The elements with one of [names] inside this one: the slicers take these wherever they are in the file. */
    private fun Node.all(vararg names: String): List<Node> {
        val found = ArrayList<Node>(); val open = ArrayDeque(children)
        while (open.isNotEmpty()) open.removeFirst().let { n -> if (n.name.local() in names) found += n; open.addAll(0, n.children) }
        return found
    }

    private fun Node.metadata(vararg keys: String) = all("metadata").lastOrNull { it.attrs["key"] in keys }?.attrs?.get("value")

    /**
     * The objects (by id) on each plate of a project, by its plater id. Null when a plate can't be read for sure: it could
     * hold any object.
     */
    fun plateObjects(archive: ZipArchive, onStep: () -> Unit = {}): Map<Int, Set<String>>? {
        val name = "Metadata/model_settings.config"
        val text = settings(archive, name) ?: return emptyMap()
        val plates = HashMap<Int, Set<String>>()
        // Both slicers write plain numbers here. Others (such as with a space, or very long) may not be read as they look.
        fun plain(text: String?) = text?.takeIf { it.length <= 9 && it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
        for (plate in Node("", emptyMap()).apply { children += parseSettings(text, name, onStep) }.all("plate")) {
            val number = plain(plate.metadata("plater_id"))?.toInt() ?: return null
            val objects = plate.all("model_instance").map { plain(it.metadata("object_id"))?.let(::idOf) ?: return null }
            if (plates.put(number, objects.toSet()) != null) return null
        }
        return plates
    }

    /** The types of the parts of each object (by its id) that has any but solid ones. */
    private fun partTypes(archive: ZipArchive, onStep: () -> Unit): Map<String, PartTypes> {
        fun objects(file: String): List<Node> {
            val text = settings(archive, file) ?: return emptyList()
            return Node("", emptyMap()).apply { children += parseSettings(text, file, onStep) }.all("object")
        }
        val types = HashMap<String, PartTypes>()
        for (o in objects("Metadata/Slic3r_PE_model.config")) {
            val volumes = o.all("volume").map { v -> v to (PartKind.of(v.metadata("volume_type")) ?: PartKind.Modifier.takeIf { v.metadata("modifier") == "1" }) }
            if (volumes.all { it.second == null }) continue
            val ranges = volumes.map { (v, kind) ->
                val first = v.attrs["firstid"]?.toIntOrNull(); val last = v.attrs["lastid"]?.toIntOrNull()
                require(first != null && last != null) { UNCLEAR }
                first..last to kind
            }
            require(types.put(idOf(o.attrs["id"]), PartTypes(ranges = ranges, lostInPrint = volumes.mapNotNullTo(HashSet()) { it.second })) == null) { UNCLEAR }
        }
        for (o in objects("Metadata/model_settings.config")) {
            val lost = HashSet<PartKind>()
            val parts = o.all("part", "volume").map { part ->
                // Older files have the type in the part's metadata, which goes before its attribute.
                val type = part.metadata("part_type", "volume_type") ?: part.attrs["subtype"]
                val kind = PartKind.of(type)
                if (kind != null) {
                    require((part.attrs["lastid"]?.toIntOrNull() ?: 0) <= 0) { UNCLEAR }
                    // PrusaSlicer's names, which mean nothing to the others in this file, and ids they don't find the part by.
                    if ('_' !in type!! || !isNumber(idOf(part.attrs["id"]))) lost += kind
                }
                idOf(part.attrs["id"]) to kind
            }
            if (parts.any { it.second != null }) require(types.put(idOf(o.attrs["id"]), PartTypes(parts, lostInPrint = lost)) == null) { UNCLEAR }
        }
        return types
    }

    /**
     * The objects (by id) of which Bambu Studio takes every copy but the first for solid throughout: those with several
     * in a file that it (or OrcaSlicer, in its name) didn't write. [model]: the root model document. One with an id too
     * long to read is refused: it can be any object's.
     */
    internal fun splitCopies(model: ByteArray): Set<String> {
        val head = model.decodeToString(0, minOf(model.size, 1 shl 20)).substringBefore("<resources")
        // Both slicers write it just so, once, and no comments or instructions but the XML declaration: anything else there
        // could hide what the file really says.
        val rest = head.removePrefix("\uFEFF").let { if (it.startsWith("<?xml ")) it.substring(6) else it }
        val own = Regex("""["']Application["']""").findAll(head).singleOrNull() != null && """<metadata name="Application">BambuStudio-""" in head && "<!" !in head && "<?" !in rest
        return if (own) emptySet() else idsIn(model, "objectid").onEach { require(it != TOO_LONG) { UNCLEAR } }.groupingBy { it }.eachCount().filterValues { it > 1 }.keys
    }

    /**
     * The ids in every [attribute] of the root model document [model], which isn't taken apart, as it can be very big. So
     * they include those in comments and the like: rather too many than one that is hidden behind them.
     */
    private fun idsIn(model: ByteArray, attribute: String): Sequence<String> = sequence {
        fun space(i: Int) = i < model.size && model[i].toInt().let { it == 32 || it in 9..13 }
        val name = attribute.encodeToByteArray()
        for (i in 1..model.size - name.size) {
            if (model[i] != name[0] || !space(i - 1) || !name.indices.all { model[i + it] == name[it] }) continue
            var at = i + name.size
            while (space(at)) at++
            if (at >= model.size || model[at++] != '='.code.toByte()) continue
            while (space(at)) at++
            val quote = model.getOrNull(at++)
            if (quote != '"'.code.toByte() && quote != '\''.code.toByte()) continue
            var end = at
            while (end < model.size && end < at + 40 && model[end] != quote) end++
            // What goes on after that isn't read: a number cut short, such as one with many zeros in front, would read as another.
            // One with an abbreviation of the file's own stays as it is: no number.
            // Only what starts like a number: a quote in a comment goes on for long too.
            if (end == at + 40 && end < model.size && model[end] != quote && model[at].toInt().toChar().let { it in '0'..'9' || it in "+-&" }) yield(TOO_LONG)
            else yield(decodeEntities(model.decodeToString(at, end)).let { if ('&' in it) it else idOf(it) })
        }
    }

    private fun parseMesh(meshNode:Node):Mesh {
        val vertices=meshNode.child("vertices")?.packed as Packed.Vertices?;val triangles=meshNode.child("triangles")?.packed as Packed.Triangles?
        if(vertices!=null&&vertices.bad>=0)throw IllegalArgumentException("Invalid 3MF vertex ${vertices.keys[vertices.bad%3]} coordinate")
        val positions=vertices?.apply { trim() }?.values ?: FloatArray(0);val indices=triangles?.apply { trim() }?.values ?: IntArray(0)
        val count=positions.size/3
        for(i in indices.indices) { require(i!=triangles!!.bad) { "Invalid 3MF triangle index" };require(indices[i] in 0 until count) { "3MF triangle index out of range" } }
        return Mesh(positions,indices)
    }

    private fun parseModel(xml:String, onStep:()->Unit):Model {
        val root=parseXml(xml,onStep);require(root.name.local()=="model") { "3MF model document has no model element" }
        val unit=when(root.attrs["unit"]?.lowercase() ?: "millimeter") { "millimeter"->1f;"inch"->25.4f;"micron"->0.001f;"centimeter"->10f;"meter"->1000f;"foot"->304.8f;else->throw IllegalArgumentException("Unsupported 3MF unit: ${root.attrs["unit"]}") }
        val objects=root.child("resources")?.children.orEmpty().filter { it.name.local()=="object" }
        val byId=LinkedHashMap<String,Node>()
        for(obj in objects) { val id=obj.attrs["id"] ?: throw IllegalArgumentException("3MF object has no id");byId[idOf(id)]=obj }
        return Model(unit,byId,root)
    }

    private fun parseTransform(value:String?):Mat4 = if(value.isNullOrBlank()) Mat4.identity() else Mat4.fromThreeMf(value)
    private fun scaleMesh(mesh:Mesh,scale:Float)=if(scale==1f)mesh else Mesh(FloatArray(mesh.positions.size){mesh.positions[it]*scale},mesh.indices.copyOf())
    private fun Node.child(local:String)=children.firstOrNull { it.name.local()==local }
    private fun String.local()=substringAfterLast(':')
    private fun normalizePath(path:String):String { val parts=ArrayList<String>();for(p in path.replace('\\','/').split('/')) when(p){"","."->Unit;".."->{if(parts.isNotEmpty())parts.removeAt(parts.lastIndex)};else->parts.add(p)};return parts.joinToString("/") }

    private fun parseXml(xml:String, onStep:()->Unit, levels:Int=Int.MAX_VALUE):Node {
        val root=Node("#root",emptyMap());val stack=ArrayList<Node>();stack.add(root);var i=0;var tags=0
        while(i<xml.length) {
            if(xml[i]!='<') { i++;continue }
            if(tags++%4096==0)onStep()
            if(xml.startsWith("<!--",i)) { val end=xml.indexOf("-->",i+4);require(end>=0) { "Malformed XML comment" };i=end+3;continue }
            if(xml.startsWith("<![CDATA[",i)) { val end=xml.indexOf("]]>",i+9);require(end>=0) { "Malformed XML CDATA" };i=end+3;continue }
            if(xml.startsWith("<?",i) || xml.startsWith("<!",i)) { i=skipTagDeclaration(xml,i);continue }
            i++
            val closing=i<xml.length && xml[i]=='/'
            if(closing)i++
            while(i<xml.length && xml[i].isWhitespace())i++
            val start=i;while(i<xml.length && isNameChar(xml[i]))i++
            require(i>start) { "Malformed XML tag" };val name=xml.substring(start,i)
            if(closing) { while(i<xml.length && xml[i]!='>')i++;require(i<xml.length) { "Unterminated XML closing tag" };require(stack.size>1&&stack.last().name==name) { "Mismatched XML closing tag" };stack.removeAt(stack.lastIndex).packed?.trim();i++;continue }
            require(stack.size<=levels) { "XML nested too deep" }
            val parent=stack.last();val packed=parent.packed?.takeIf { it.element==name.local() }
            val attrs=if(packed==null)LinkedHashMap<String,String>() else null;val numbers=if(packed!=null)arrayOfNulls<String>(3) else null;var self=false
            while(i<xml.length) {
                while(i<xml.length && (xml[i].isWhitespace() || xml[i]=='/')) { if(xml[i]=='/')self=true;i++ }
                if(i>=xml.length)throw IllegalArgumentException("Unterminated XML start tag")
                if(xml[i]=='>') { i++;break }
                val a=i;while(i<xml.length && isNameChar(xml[i]))i++;require(i>a) { "Malformed XML attribute" };val key=xml.substring(a,i)
                while(i<xml.length && xml[i].isWhitespace())i++;require(i<xml.length && xml[i]=='=') { "XML attribute lacks value" };i++;while(i<xml.length&&xml[i].isWhitespace())i++
                require(i<xml.length && (xml[i]=='\''||xml[i]=='\"')) { "XML attribute value must be quoted" };val quote=xml[i++];val v=i;while(i<xml.length&&xml[i]!=quote)i++;require(i<xml.length) { "Unterminated XML attribute" }
                if(attrs!=null)attrs[key]=decodeEntities(xml.substring(v,i)) else { val k=packed!!.keys.indexOf(key);if(k>=0)numbers!![k]=decodeEntities(xml.substring(v,i)) }
                i++
            }
            if(packed!=null) { packed.add(numbers!!);if(!self)stack.add(Node(name,emptyMap()));continue }
            // Only a mesh's own numbers are packed: "vertices" and "triangles" elsewhere mean nothing here.
            val node=Node(name,attrs!!,if(parent.name.local()=="mesh")Packed.of(name.local()) else null)
            if(parent.packed==null)parent.children.add(node)
            if(!self)stack.add(node)
        }
        require(stack.size==1) { "Unfinished XML document" }
        return root.children.firstOrNull() ?: throw IllegalArgumentException("Empty XML document")
    }
    private fun isNameChar(c:Char)=c.isLetterOrDigit()||c=='_'||c==':'||c=='-'||c=='.'
    private fun skipTagDeclaration(xml:String,start:Int):Int { var i=start;var quote='\u0000';var brackets=0;while(i<xml.length) { val c=xml[i++];if(quote!='\u0000'){if(c==quote)quote='\u0000'}else when(c){'\'', '\"'->quote=c;'['->brackets++;']'->brackets--; '>'->if(brackets<=0)return i} };throw IllegalArgumentException("Unterminated XML declaration") }
    private fun decodeEntities(s:String):String {
        if('&' !in s)return s
        val out=StringBuilder(s.length);var i=0
        while(i<s.length) { if(s[i]!='&'){out.append(s[i++]);continue};val end=s.indexOf(';',i+1);if(end<0){out.append(s[i++]);continue};val entity=s.substring(i+1,end);val ch=when(entity){"amp"->"&";"lt"->"<";"gt"->">";"quot"->"\"";"apos"->"'";else->if(entity.startsWith("#x")) entity.substring(2).toIntOrNull(16)?.toChar()?.toString() else if(entity.startsWith("#"))entity.substring(1).toIntOrNull()?.toChar()?.toString() else null};if(ch==null){out.append(s,i,end+1)}else out.append(ch);i=end+1 }
        return out.toString()
    }

    /** Formats a float as a fixed six-decimal number, retaining a negative zero sign. */
    fun formatFixed6(v:Float):String {
        require(v.isFinite()) { "Cannot format a non-finite number" }
        val negative=v.toRawBits()<0
        val scaled=kotlin.math.abs(v.toDouble())*1_000_000.0
        require(scaled < Long.MAX_VALUE.toDouble()) { "Number is too large to format" }
        val base=floor(scaled);val fraction=scaled-base
        var rounded=base.toLong()
        if(fraction>0.5 || (fraction==0.5 && rounded%2L!=0L))rounded++
        val whole=rounded/1_000_000L;val decimals=(rounded%1_000_000L).toString().padStart(6,'0')
        return (if(negative)"-" else "")+whole.toString()+"."+decimals
    }

    /** Text for an XML attribute value: names come from files and must not break the document. */
    fun escapeXml(s: String): String = buildString { for (c in s) when (c) { '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;"); '\'' -> append("&apos;"); else -> if (c < ' ') append(' ') else append(c) } }

    /**
     * A plain 3MF of [objects]. [profiles]: each object's engine height profile (null or missing: uniform layers), in
     * Bambu Studio's and OrcaSlicer's Metadata/layer_heights_profile.txt; the objects' own layer settings go along in
     * Pandy's Metadata/pandy_layer_heights.json, which the engines ignore. [bedType] (the slicer's name, e.g. "Textured PEI Plate") goes into the plate's own settings,
     * the only place the slicers' command line takes it from: a bed type in the process settings is ignored. The objects'
     * filaments go there too, once one isn't printed with the first.
     */
    fun writePlain(objects:List<SceneObject>, bedType:String?=null, profiles:List<List<Double>?> = emptyList()):ByteArray {
        val res=StringBuilder();val build=StringBuilder()
        for(i in objects.indices) {
            val obj=objects[i];val id=i+1;res.append("<object id=\"").append(id).append("\" name=\"").append(escapeXml(obj.name)).append("\" type=\"model\"><mesh><vertices>")
            for(v in 0 until obj.mesh.vertexCount)res.append("<vertex x=\"").append(formatFixed6(obj.mesh.positions[v*3])).append("\" y=\"").append(formatFixed6(obj.mesh.positions[v*3+1])).append("\" z=\"").append(formatFixed6(obj.mesh.positions[v*3+2])).append("\"/>")
            res.append("</vertices><triangles>")
            for(t in 0 until obj.mesh.triangleCount)res.append("<triangle v1=\"").append(obj.mesh.indices[t*3]).append("\" v2=\"").append(obj.mesh.indices[t*3+1]).append("\" v3=\"").append(obj.mesh.indices[t*3+2]).append("\"/>")
            res.append("</triangles></mesh></object>")
            val transform=obj.transform
            val t=listOf(transform.m[0],transform.m[1],transform.m[2],transform.m[4],transform.m[5],transform.m[6],transform.m[8],transform.m[9],transform.m[10],transform.m[12],transform.m[13],transform.m[14])
            build.append("<item objectid=\"").append(id).append("\" transform=\"").append(t.joinToString(" "){formatFixed6(it)}).append("\" printable=\"1\"/>")
        }
        val model="<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<model unit=\"millimeter\" xml:lang=\"en-US\" xmlns=\"http://schemas.microsoft.com/3dmanufacturing/core/2015/02\"><resources>${res}</resources><build>${build}</build></model>"
        val types="<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"model\" ContentType=\"application/vnd.ms-package.3dmanufacturing-3dmodel+xml\"/></Types>"
        val rels="<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Target=\"/3D/3dmodel.model\" Id=\"rel0\" Type=\"http://schemas.microsoft.com/3dmanufacturing/2013/01/3dmodel\"/></Relationships>"
        return Zip.write(listOf("[Content_Types].xml" to types.encodeToByteArray(),"_rels/.rels" to rels.encodeToByteArray(),"3D/3dmodel.model" to model.encodeToByteArray())+listOfNotNull(bedType?.let{"Metadata/model_settings.config" to plateSettings(objects,it).encodeToByteArray()})+LayerFiles.write(objects, profiles))
    }

    private fun plateSettings(objects:List<SceneObject>, bedType:String):String {
        val filaments=if(objects.all { it.filament==0 })"" else objects.withIndex().joinToString(""){ (i,o)-> "<object id=\"${i+1}\"><metadata key=\"extruder\" value=\"${o.filament+1}\"/></object>" }
        val instances=(1..objects.size).joinToString(""){ "<model_instance><metadata key=\"object_id\" value=\"$it\"/><metadata key=\"instance_id\" value=\"0\"/></model_instance>" }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<config>$filaments<plate><metadata key=\"plater_id\" value=\"1\"/><metadata key=\"bed_type\" value=\"${escapeXml(bedType)}\"/>$instances</plate></config>\n"
    }
}
