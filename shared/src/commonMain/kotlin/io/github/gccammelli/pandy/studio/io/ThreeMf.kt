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
 * [helpers]: the parts of the file's object that aren't solid and so aren't in [mesh].
 */
data class SceneObject(val name: String, val mesh: Mesh, val transform: Mat4, val layers: LayerHeights = LayerHeights.UNIFORM, val helpers: HelperParts = HelperParts.NONE)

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
        val primary=ROOT.takeIf { it in names } ?: names.firstOrNull { it.endsWith(".model") }
            ?: throw IllegalArgumentException("3MF archive has no model document")
        // One model document is unpacked at a time, and only its packed numbers stay: a project has one for every object.
        fun parse(entry:String):Model = parseModel(zip { archive.read(entry)!! }.decodeToString(), onStep)
        val rootModel=parse(primary)
        val docs=hashMapOf(primary to rootModel)
        fun document(path:String):Model? = docs[path] ?: if(path in names) parse(path).also { docs[path]=it } else null
        val result=ArrayList<Pair<Pair<String,Int>,SceneObject>>();val builds=rootModel.root.child("build")?.children.orEmpty().filter { it.name.local()=="item" }
        var number=1; val seen=HashMap<String,Int>()
        val layers=LayerFiles.read(zip { archive.read(LayerFiles::isLayerFile) }, rootModel.objects.keys.toList())
        val types=partTypes(archive,onStep)
        for(item in builds) {
            val objectId=item.attrs["objectid"] ?: throw IllegalArgumentException("3MF build item has no objectid")
            val instance=seen.getOrElse(objectId) { 0 }; seen[objectId]=instance+1
            if(only!=null&&(objectId to instance) !in only) continue
            val node=rootModel.objects[objectId] ?: throw IllegalArgumentException("3MF object $objectId was not found")
            val (mesh,helpers)=solidMesh(node,rootModel,::document,types[objectId] ?: PartTypes())
            val transform=parseTransform(item.attrs["transform"])
            val scaled=scaleMesh(mesh,rootModel.unit)
            val mmTransform=Mat4.translation(transform.m[12]*rootModel.unit,transform.m[13]*rootModel.unit,transform.m[14]*rootModel.unit) * Mat4(floatArrayOf(transform.m[0],transform.m[1],transform.m[2],0f,transform.m[4],transform.m[5],transform.m[6],0f,transform.m[8],transform.m[9],transform.m[10],0f,0f,0f,0f,1f))
            result.add((objectId to instance) to SceneObject(node.attrs["name"] ?: "Object $number",scaled,mmTransform,layers[objectId] ?: LayerHeights.UNIFORM,helpers));number++
        }
        return result
    }

    /** A mesh an object is made of: the [node] that has it, [depth] components down, and [place], which takes it to the object. */
    private class Part(val node: Node, val depth: Int, val place: (Mesh) -> Mesh)

    /** The object's own mesh and those of its components, however deep, in document order. */
    private fun parts(node: Node, model: Model, document: (String) -> Model?, visiting: MutableSet<Node> = HashSet(), depth: Int = 0, place: (Mesh) -> Mesh = { it }): List<Part> {
        require(visiting.add(node)) { "Cyclic 3MF object components" }
        val parts = ArrayList<Part>()
        if (node.child("mesh") != null) parts += Part(node, depth, place)
        for (c in node.child("components")?.children.orEmpty().filter { it.name.local() == "component" }) {
            val id = c.attrs["objectid"] ?: throw IllegalArgumentException("3MF component has no objectid")
            val path = c.attrs.entries.firstOrNull { it.key.substringAfter(':') == "path" }?.value
            val refModel = if (path == null) model else document(normalizePath(path)) ?: throw IllegalArgumentException("3MF component model not found: $path")
            val ref = refModel.objects[id] ?: throw IllegalArgumentException("3MF component object $id was not found")
            val transform = parseTransform(c.attrs["transform"])
            parts += parts(ref, refModel, document, visiting, depth + 1) { place(scaleMesh(it, refModel.unit / model.unit).transformed(transform)) }
        }
        visiting.remove(node)
        return parts
    }

    /** The object's solid parts as one mesh, and what its other parts were. [types]: what its slicer says each part is. */
    private fun solidMesh(node: Node, model: Model, document: (String) -> Model?, types: PartTypes): Pair<Mesh, HelperParts> {
        val parts = parts(node, model, document)
        // The slicers go through the components level by level, passing over empty ones, and look for each at the same
        // place in the list of types first: two model files can each have a part 1.
        val listed = if (types.parts.isEmpty()) emptyMap() else
            parts.filter { (it.node.child("mesh")?.child("triangles")?.packed?.count ?: 0) > 0 }.sortedBy { it.depth }.withIndex().associate { (i, part) -> part to i }
        var left = HelperParts.NONE
        val meshes = parts.mapNotNull { part ->
            val kind = listed[part]?.let { types.kind(it, part.node.attrs["id"]) }
            if (kind != null) { left += HelperParts(setOf(kind)); return@mapNotNull null }
            val ranges = if (part.node === node) types.ranges else emptyList()
            if (ranges.isNotEmpty()) left += HelperParts(ranges.mapTo(HashSet()) { it.second }, foreign = true)
            part.place(parseMesh(part.node.child("mesh")!!).without(ranges.map { it.first }))
        }
        return (meshes.singleOrNull() ?: Mesh.merged(meshes)) to left
    }

    /**
     * What an object's parts are. [parts]: each part's id and type, as Bambu Studio and OrcaSlicer write them. [ranges]:
     * PrusaSlicer's helper parts, which are triangles of the object's own mesh.
     */
    private class PartTypes(val parts: List<Pair<String?, PartKind?>> = emptyList(), val ranges: List<Pair<IntRange, PartKind>> = emptyList()) {
        private val byId = parts.reversed().toMap() // of several with one id, the first
        fun kind(index: Int, id: String?): PartKind? = parts.getOrNull(index)?.takeIf { it.first == id }.let { if (it != null) it.second else byId[id] }
    }

    /** The helper parts of each object (by its id) that has any, without reading the meshes. */
    fun helperParts(archive: ZipArchive, onStep: () -> Unit = {}): Map<String, HelperParts> = partTypes(archive, onStep).mapValues { (_, types) ->
        HelperParts((types.parts.mapNotNull { it.second } + types.ranges.map { it.second }).toSet(), foreign = types.ranges.isNotEmpty())
    }

    /** The types of the parts of each object (by its id) that has any but solid ones. */
    private fun partTypes(archive: ZipArchive, onStep: () -> Unit): Map<String, PartTypes> {
        fun objects(file: String): List<Node> = zip { archive.read { it.equals(file, ignoreCase = true) } }.values.firstOrNull()?.decodeToString()
            ?.takeIf { "<object" in it }?.let { parseXml(it, onStep) }?.children.orEmpty().filter { it.name.local() == "object" }
        fun Node.metadata(vararg keys: String) = children.lastOrNull { it.name.local() == "metadata" && it.attrs["key"] in keys }?.attrs?.get("value")
        fun Node.each(name: String) = children.filter { it.name.local() == name }
        val types = HashMap<String, PartTypes>()
        for (o in objects("Metadata/Slic3r_PE_model.config")) {
            val ranges = o.each("volume").mapNotNull { v ->
                val kind = PartKind.of(v.metadata("volume_type")) ?: PartKind.Modifier.takeIf { v.metadata("modifier") == "1" } ?: return@mapNotNull null
                val first = v.attrs["firstid"]?.toIntOrNull(); val last = v.attrs["lastid"]?.toIntOrNull()
                require(first != null && last != null) { "A part of this project doesn't say which triangles it has." }
                first..last to kind
            }
            if (ranges.isNotEmpty()) types[o.attrs["id"] ?: continue] = PartTypes(ranges = ranges)
        }
        for (o in objects("Metadata/model_settings.config")) {
            // Older files have the type in the part's metadata, which goes before its attribute.
            val parts = o.each("part").map { it.attrs["id"] to PartKind.of(it.metadata("part_type", "volume_type") ?: it.attrs["subtype"]) }
            if (parts.any { it.second != null }) types[o.attrs["id"] ?: continue] = PartTypes(parts)
        }
        return types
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
        for(obj in objects) { val id=obj.attrs["id"] ?: throw IllegalArgumentException("3MF object has no id");byId[id]=obj }
        return Model(unit,byId,root)
    }

    private fun parseTransform(value:String?):Mat4 = if(value.isNullOrBlank()) Mat4.identity() else Mat4.fromThreeMf(value)
    private fun scaleMesh(mesh:Mesh,scale:Float)=if(scale==1f)mesh else Mesh(FloatArray(mesh.positions.size){mesh.positions[it]*scale},mesh.indices.copyOf())
    private fun Node.child(local:String)=children.firstOrNull { it.name.local()==local }
    private fun String.local()=substringAfterLast(':')
    private fun normalizePath(path:String):String { val parts=ArrayList<String>();for(p in path.replace('\\','/').split('/')) when(p){"","."->Unit;".."->{if(parts.isNotEmpty())parts.removeAt(parts.lastIndex)};else->parts.add(p)};return parts.joinToString("/") }

    private fun parseXml(xml:String, onStep:()->Unit):Node {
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
            if(closing) { while(i<xml.length && xml[i]!='>')i++;require(i<xml.length) { "Unterminated XML closing tag" };if(stack.size>1)stack.removeAt(stack.lastIndex).packed?.trim();i++;continue }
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
     * the only place the slicers' command line takes it from: a bed type in the process settings is ignored.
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
        return Zip.write(listOf("[Content_Types].xml" to types.encodeToByteArray(),"_rels/.rels" to rels.encodeToByteArray(),"3D/3dmodel.model" to model.encodeToByteArray())+listOfNotNull(bedType?.let{"Metadata/model_settings.config" to plateSettings(objects.size,it).encodeToByteArray()})+LayerFiles.write(objects, profiles))
    }

    private fun plateSettings(objectCount:Int, bedType:String):String {
        val instances=(1..objectCount).joinToString(""){ "<model_instance><metadata key=\"object_id\" value=\"$it\"/><metadata key=\"instance_id\" value=\"0\"/></model_instance>" }
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<config><plate><metadata key=\"plater_id\" value=\"1\"/><metadata key=\"bed_type\" value=\"${escapeXml(bedType)}\"/>$instances</plate></config>\n"
    }
}
