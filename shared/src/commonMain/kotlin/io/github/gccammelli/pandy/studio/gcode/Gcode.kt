// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.gcode

import kotlin.math.*

/**
 * Bambu/Marlin print feature categories in preview order, each with the colour Bambu Studio's and OrcaSlicer's
 * line-type preview give it (OrcaSlicer's libvgcode table; the ones on a sliced Bambu plate checked against Bambu Studio 2.8).
 */
enum class Feature(val color: String) {
    OUTER_WALL("#FF7D38"), INNER_WALL("#FFE64D"), OVERHANG_WALL("#1F1FFF"), SPARSE_INFILL("#B03029"), INTERNAL_SOLID_INFILL("#9654CC"),
    TOP_SURFACE("#F04040"), BOTTOM_SURFACE("#665CC7"), BRIDGE("#4D80BA"), GAP_FILL("#FFFFFF"), SKIRT("#00876E"), BRIM("#003B6E"),
    SUPPORT("#00FF00"), SUPPORT_INTERFACE("#008000"), SUPPORT_TRANSITION("#004000"), PRIME_TOWER("#B3E3AB"), IRONING("#FF8C69"),
    CUSTOM("#5ED194"), TRAVEL("#38489B"), OTHER("#E6B3B3"),
}

/**
 * A layer's line segments and the feature, width, and tool associated with each segment. [height] is the layer's
 * thickness and every width is in millimetres and positive, so the preview can draw each extrusion at its real size.
 */
class Layer(val z: Float, val height: Float, val segments: FloatArray, val features: ByteArray, val widths: FloatArray, val tools: ByteArray)

/** Header estimates and material statistics, when supplied by the slicer. */
data class Stats(val estimatedSeconds: Int?, val filamentLengthMm: Float?, val filamentGrams: Float?, val layerCount: Int?)

/** Parsed preview geometry with print metadata; [nozzleDiameter] is the first extruder's, from the slicer's config block. */
class GcodeModel(val layers: List<Layer>, val stats: Stats, val nozzleDiameter: Float? = null)

/** Single-pass parser for Bambu Studio plate G-code previews. */
object GcodeParser {
    private class Floats(initial:Int=128) {
        var data=FloatArray(initial);var size=0
        fun add(v:Float){if(size==data.size)data=data.copyOf(max(16,data.size*2));data[size++]=v}
        fun result()=data.copyOf(size)
    }
    private class Bytes(initial:Int=64) {
        var data=ByteArray(initial);var size=0
        fun add(v:Byte){if(size==data.size)data=data.copyOf(max(16,data.size*2));data[size++]=v}
        fun result()=data.copyOf(size)
    }
    private class BuildingLayer(var z:Float=0f,var height:Float=0f) {
        val segments=Floats();val features=Bytes();val widths=Floats();val tools=Bytes()
        /** Widths are final here: a negative one is a move without a LINE_WIDTH comment, stored as -(E per mm). */
        fun finish(height:Float,resolve:(Float,Float,Int)->Float):Layer {
            val w=widths.result();val t=tools.result()
            for(i in w.indices)if(w[i]<=0f)w[i]=resolve(-w[i],height,t[i].toInt())
            return Layer(z,height,segments.result(),features.result(),w,t)
        }
        /** Puts [before]'s segments ahead of this layer's own. */
        fun prepend(before:BuildingLayer):BuildingLayer {
            val merged=BuildingLayer(z,height)
            for(l in listOf(before,this)){for(i in 0 until l.segments.size)merged.segments.add(l.segments.data[i]);for(i in 0 until l.count){merged.features.add(l.features.data[i]);merged.widths.add(l.widths.data[i]);merged.tools.add(l.tools.data[i])}}
            return merged
        }
        fun append(a:FloatArray,b:FloatArray,feature:Feature,width:Float,tool:Int){for(v in a)segments.add(v);for(v in b)segments.add(v);features.add(feature.ordinal.toByte());widths.add(width);tools.add(tool.toByte())}
        val count get()=features.size
    }

    fun parse(text:CharSequence,includeTravel:Boolean=false):GcodeModel {
        var x=0f;var y=0f;var z=0f;var e=0f;var xyzAbsolute=true;var eAbsolute=true;var tool=0;var width=0f
        var feature=Feature.OTHER;var current=BuildingLayer();val layers=ArrayList<BuildingLayer>();layers.add(current)
        var explicitLayers=false;var currentLayerZ:Float?=null;var pendingChange=false;var firstMarker=-1
        var estimated:Int?=null;var filamentLength:Float?=null;var filamentGrams:Float?=null;var layerCount:Int?=null
        var nozzles=FloatArray(0);var filaments=FloatArray(0)
        var lineStart=0
        while(lineStart<text.length) {
            var end=lineStart;while(end<text.length&&text[end]!='\n'&&text[end]!='\r')end++
            var comment=end;for(i in lineStart until end)if(text[i]==';'){comment=i;break}
            if(comment<end) {
                val raw=text.subSequence(comment+1,end).toString().trim();val low=raw.lowercase()
                when {
                    low=="change_layer"->{ explicitLayers=true;pendingChange=true;current=BuildingLayer();layers.add(current);currentLayerZ=null;if(firstMarker<0)firstMarker=layers.size-1 }
                    low.startsWith("z_height:")->raw.substringAfter(':').trim().toFloatOrNull()?.let { current.z=it;currentLayerZ=it;pendingChange=false }
                    low.startsWith("layer_height:")->raw.substringAfter(':').trim().toFloatOrNull()?.let { current.height=it }
                    low.startsWith("line_width:")->raw.substringAfter(':').trim().toFloatOrNull()?.takeIf { it>=0f }?.let { width=it }
                    low.startsWith("feature:")->feature=featureFrom(raw.substringAfter(':').trim())
                    // The config block: "; nozzle_diameter = 0.4" (one value per extruder, "0.4,0.4" on an H2D).
                    low.startsWith("nozzle_diameter =")->nozzles=listAfterEquals(raw)
                    low.startsWith("filament_diameter =")->filaments=listAfterEquals(raw)
                    // Bambu writes "; model printing time: 1h 33m 18s; total estimated time: 1h 41m 21s" on one line, or
                    // "; estimated printing time (normal mode) = 1h 37m 48s".
                    low.contains("total estimated time:")->estimated=parseDuration(raw.substring(low.indexOf("total estimated time:")+21).substringBefore(';'))
                    low.startsWith("estimated printing time")->if(estimated==null)estimated=parseDuration(raw.substringAfter('=').substringBefore(';'))
                    low.startsWith("model printing time:")->if(estimated==null)estimated=parseDuration(raw.substringAfter(':').substringBefore(';'))
                    low.startsWith("total filament length [mm]")->filamentLength=sumAfter(':',raw)
                    low.startsWith("total filament weight [g]")->filamentGrams=sumAfter(':',raw)
                    low.startsWith("total layer number:")->layerCount=valueAfterColon(raw)?.toInt()
                    // OrcaSlicer writes "; filament used [mm] = 2740.80, 0.00" at the end, one value per filament.
                    low.startsWith("filament used [mm]")->filamentLength=sumAfter('=',raw)
                    low.startsWith("filament used [g]")->filamentGrams=sumAfter('=',raw)
                }
            }
            val stop=comment;var i=lineStart;var command='\u0000';var code=Float.NaN
            var first=true
            var hasX=false;var hasY=false;var hasZ=false;var hasE=false;var hasI=false;var hasJ=false
            var vx=0f;var vy=0f;var vz=0f;var ve=0f;var vi=0f;var vj=0f
            while(i<stop) {
                while(i<stop&&(text[i].isWhitespace()||text[i]=='*'))i++
                if(i>=stop)break
                val letter=text[i].uppercaseChar()
                if(!letter.isLetter()){i++;continue};i++
                val leads=first;first=first&&letter=='N' // a line number comes before the command
                while(i<stop&&text[i].isWhitespace())i++
                val parsed=readNumber(text,i,stop);i=parsed.second
                if(parsed.first==null)continue
                val n=parsed.first!!
                when(letter) {
                    'G','M'->{if(letter=='G'){command='G';code=n}else if(code.isNaN()){command='M';code=n}}
                    // A tool change is a line of its own; as a parameter ("M620.11 P1 T5", "SYNC T8") T means something else.
                    'T'->{if(leads&&n>=0f&&n<100f&&n.toInt().toFloat()==n)tool=n.toInt()}
                    'X'->{hasX=true;vx=n};'Y'->{hasY=true;vy=n};'Z'->{hasZ=true;vz=n};'E'->{hasE=true;ve=n};'I'->{hasI=true;vi=n};'J'->{hasJ=true;vj=n}
                }
            }
            if(!code.isNaN()) {
                if(command=='G'&&code==90f)xyzAbsolute=true
                else if(command=='G'&&code==91f)xyzAbsolute=false
                else if(command=='M'&&code==82f)eAbsolute=true
                else if(command=='M'&&code==83f)eAbsolute=false
                else if(command=='G'&&code==92f){if(hasE)e=ve}
                else if(command=='G'&&(code==0f||code==1f||code==2f||code==3f)) {
                    val nx=if(hasX){if(xyzAbsolute)vx else x+vx}else x
                    val ny=if(hasY){if(xyzAbsolute)vy else y+vy}else y
                    val nz=if(hasZ){if(xyzAbsolute)vz else z+vz}else z
                    val ne=if(hasE)ve else e
                    val extrusion=code!=0f&&hasE&&(if(eAbsolute)ne>e else ne>0f)
                    // Without a LINE_WIDTH comment the width comes from the filament pushed per millimetre, once the
                    // layer height and filament diameter are known (see finish); carried as a negative number until then.
                    val segmentWidth=if(width>0f||!extrusion)width else {
                        val length=if(code==2f||code==3f)arcLength(x,y,z,nx,ny,nz,if(hasI)vi else 0f,if(hasJ)vj else 0f,code==2f) else sqrt((nx-x)*(nx-x)+(ny-y)*(ny-y)+(nz-z)*(nz-z))
                        if(length>1e-6f)-((if(eAbsolute)ne-e else ne)/length) else 0f
                    }
                    val selected=if(extrusion)feature else if(includeTravel)Feature.TRAVEL else null
                    if(hasZ&&pendingChange){current.z=nz;currentLayerZ=nz;pendingChange=false}
                    else if(hasZ&&!explicitLayers&&currentLayerZ!=null&&nz>currentLayerZ!!+0.0001f) { if(current.count>0){current=BuildingLayer();layers.add(current)};current.z=nz;currentLayerZ=nz }
                    else if(hasZ&&currentLayerZ==null){current.z=nz;currentLayerZ=nz}
                    if(selected!=null) {
                        val start=floatArrayOf(x,y,z);val finish=floatArrayOf(nx,ny,nz)
                        if(code==2f||code==3f) {
                            if(hasI||hasJ)appendArc(current,start,finish,if(hasI)vi else 0f,if(hasJ)vj else 0f,code==2f,selected,segmentWidth,tool)
                            else current.append(start,finish,selected,segmentWidth,tool)
                        } else if(x!=nx||y!=ny||z!=nz) current.append(start,finish,selected,segmentWidth,tool)
                    }
                    x=nx;y=ny;z=nz;if(hasE)e=ne
                }
            }
            lineStart=end
            while(lineStart<text.length&&(text[lineStart]=='\r'||text[lineStart]=='\n'))lineStart++
        }
        // A layer without a LAYER_HEIGHT comment is as thick as the gap to the layer below it, but never thicker than
        // the nozzle: the start G-code's purge ends with the nozzle lifted well clear of the plate.
        val nozzle=nozzles.firstOrNull()?.takeIf { it>0f }
        fun nozzleFor(tool:Int)=(nozzles.getOrNull(tool)?:nozzle)?.takeIf { it>0f }?:DEFAULT_NOZZLE
        fun resolve(ePerMm:Float,height:Float,tool:Int):Float {
            val n=nozzleFor(tool);val fd=(filaments.getOrNull(tool)?:filaments.firstOrNull())?.takeIf { it>0f }?:DEFAULT_FILAMENT
            if(ePerMm<=0f||height<=0f)return n*1.05f
            // The slicers' flow model: a rectangle with semicircular ends, area = (w - h) * h + pi * (h / 2)^2.
            val area=ePerMm*PI.toFloat()*fd*fd/4f
            return (area/height+height*(1f-PI.toFloat()/4f)).coerceIn(n*0.25f,n*3f)
        }
        // Bambu's start G-code (the purge line, possibly at several heights) runs before the first CHANGE_LAYER; like
        // Bambu Studio, show it as part of layer 1 rather than as layers of its own, so the layer numbers and count
        // match the slicer's. Unless the header's layer count says the marked layers are not all of them, which means
        // the file marks only the changes between layers and what came first is a real layer.
        if(firstMarker>0) {
            val before=layers.subList(0,firstMarker).filter { it.count>0 }
            val marked=layers.subList(firstMarker,layers.size).count { it.count>0 }
            if(before.isNotEmpty()&&marked>0&&(layerCount==null||layerCount==marked)) {
                var first=layers[firstMarker];for(l in before.asReversed())first=first.prepend(l)
                layers[firstMarker]=first;layers.subList(0,firstMarker).clear()
            }
        }
        var below=0f
        val completed=layers.filter { it.count>0 }.map { b ->
            val h=if(b.height>0f)b.height else (b.z-below).takeIf { it>0.001f }?.coerceAtMost(nozzle?:DEFAULT_NOZZLE)?:(nozzle?:DEFAULT_NOZZLE)/2f
            below=b.z;b.finish(h,::resolve)
        }
        return GcodeModel(completed,Stats(estimated,filamentLength,filamentGrams,layerCount),nozzle)
    }

    private const val DEFAULT_NOZZLE=0.4f
    private const val DEFAULT_FILAMENT=1.75f

    private fun arcLength(x:Float,y:Float,z:Float,nx:Float,ny:Float,nz:Float,oi:Float,oj:Float,clockwise:Boolean):Float {
        val cx=x+oi;val cy=y+oj;val radius=sqrt(oi*oi+oj*oj)
        if(radius<=0f)return sqrt((nx-x)*(nx-x)+(ny-y)*(ny-y)+(nz-z)*(nz-z))
        var sweep=atan2(ny-cy,nx-cx)-atan2(y-cy,x-cx)
        if(clockwise){while(sweep>=0f)sweep-=2f*PI.toFloat()}else{while(sweep<=0f)sweep+=2f*PI.toFloat()}
        if(abs(nx-x)<1e-6f&&abs(ny-y)<1e-6f)sweep=2f*PI.toFloat()
        val planar=radius*abs(sweep);return sqrt(planar*planar+(nz-z)*(nz-z))
    }

    private fun featureFrom(value:String):Feature=when(value.trim().lowercase()) {
        "outer wall"->Feature.OUTER_WALL;"inner wall"->Feature.INNER_WALL;"overhang wall"->Feature.OVERHANG_WALL;"sparse infill"->Feature.SPARSE_INFILL;"internal solid infill"->Feature.INTERNAL_SOLID_INFILL;"top surface"->Feature.TOP_SURFACE;"bottom surface"->Feature.BOTTOM_SURFACE;"bridge","internal bridge"->Feature.BRIDGE;"gap infill"->Feature.GAP_FILL;"skirt"->Feature.SKIRT;"brim"->Feature.BRIM;"support"->Feature.SUPPORT;"support interface"->Feature.SUPPORT_INTERFACE;"support transition"->Feature.SUPPORT_TRANSITION;"prime tower"->Feature.PRIME_TOWER;"ironing"->Feature.IRONING;"custom"->Feature.CUSTOM;"travel"->Feature.TRAVEL;else->Feature.OTHER
    }

    private fun appendArc(layer:BuildingLayer,start:FloatArray,end:FloatArray,oi:Float,oj:Float,clockwise:Boolean,feature:Feature,width:Float,tool:Int) {
        val cx=start[0]+oi;val cy=start[1]+oj;val dx=start[0]-cx;val dy=start[1]-cy;val radius=sqrt(dx*dx+dy*dy)
        if(radius<=0f){layer.append(start,end,feature,width,tool);return}
        val a0=atan2(dy,dx);val a1=atan2(end[1]-cy,end[0]-cx)
        var sweep=a1-a0
        if(clockwise){while(sweep>=0f)sweep-=2f*PI.toFloat()}else{while(sweep<=0f)sweep+=2f*PI.toFloat()}
        if(abs(end[0]-start[0])<1e-6f&&abs(end[1]-start[1])<1e-6f)sweep=if(clockwise)-2f*PI.toFloat() else 2f*PI.toFloat()
        val chordAngle=if(radius<=0.25f)PI.toFloat() else 2f*asin((0.25f/radius).coerceIn(-1f,1f))
        val maxAngle=min(5f*PI.toFloat()/180f,chordAngle).coerceAtLeast(0.0001f)
        var steps=ceil(abs(sweep)/maxAngle).toInt().coerceAtLeast(1)
        val dz=abs(end[2]-start[2])
        while (sqrt((2f*radius*sin(abs(sweep)/(2f*steps))).pow(2)+(dz/steps).pow(2))>0.5f) steps++
        var previous=start
        for(step in 1..steps) {
            val q=step.toFloat()/steps;val angle=a0+sweep*q
            val point=if(step==steps)end else floatArrayOf(cx+radius*cos(angle),cy+radius*sin(angle),start[2]+(end[2]-start[2])*q)
            layer.append(previous,point,feature,width,tool);previous=point
        }
    }

    private fun readNumber(s:CharSequence,begin:Int,end:Int):Pair<Float?,Int> {
        var i=begin;var sign=1.0
        if(i<end&&(s[i]=='+'||s[i]=='-')){if(s[i]=='-')sign=-1.0;i++}
        var value=0.0;var digits=0
        while(i<end&&s[i].isDigit()){value=value*10+(s[i].code-48);i++;digits++}
        if(i<end&&s[i]=='.'){i++;var place=0.1;while(i<end&&s[i].isDigit()){value+=(s[i].code-48)*place;place*=0.1;i++;digits++}}
        if(digits==0)return null to begin
        if(i<end&&(s[i]=='e'||s[i]=='E')) {
            var j=i+1;var expSign=1
            if(j<end&&(s[j]=='+'||s[j]=='-')){if(s[j]=='-')expSign=-1;j++}
            val ds=j;var exponent=0
            while(j<end&&s[j].isDigit()){exponent=exponent*10+(s[j].code-48);j++}
            if(j>ds){value*=10.0.pow(exponent*expSign);i=j}
        }
        return (value*sign).toFloat() to i
    }

    private fun valueAfterColon(s:String):Float? { val i=s.indexOf(':');return if(i<0)null else s.substring(i+1).trim().substringBefore(' ').toFloatOrNull() }
    private fun listAfterEquals(s:String):FloatArray=s.substringAfter('=',"").substringBefore(';').split(',').mapNotNull { it.trim().substringBefore(' ').toFloatOrNull() }.toFloatArray()
    /** A total after [separator]: both engines write one number for each filament, separated by commas. */
    private fun sumAfter(separator:Char,s:String):Float? {
        val values=s.substringAfter(separator,"").split(',').map { it.trim().toFloatOrNull()?.takeIf { n->n.isFinite() }?:return null }
        return values.sum()
    }
    private fun parseDuration(s:String):Int? {
        var total=0.0;var seen=false;var i=0
        while(i<s.length) {
            while(i<s.length&&!s[i].isDigit())i++
            if(i>=s.length)break
            var n=0;while(i<s.length&&s[i].isDigit()){n=n*10+(s[i].code-48);i++}
            while(i<s.length&&s[i].isWhitespace())i++
            if(i<s.length)when(s[i].lowercaseChar()){'d'->{total+=n*86400.0;seen=true;i++};'h'->{total+=n*3600.0;seen=true;i++};'m'->{total+=n*60.0;seen=true;i++};'s'->{total+=n;seen=true;i++};else->Unit}
        }
        return if(seen)total.toInt() else null
    }
}
