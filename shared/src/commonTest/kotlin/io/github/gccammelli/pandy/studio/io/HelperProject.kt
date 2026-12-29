// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

import io.github.gccammelli.pandy.studio.model.Mesh
import io.github.gccammelli.pandy.studio.model.Shapes

internal fun meshXml(m: Mesh) = "<mesh><vertices>" + (0 until m.vertexCount).joinToString("") { """<vertex x="${m.positions[it * 3]}" y="${m.positions[it * 3 + 1]}" z="${m.positions[it * 3 + 2]}"/>""" } +
    "</vertices><triangles>" + (0 until m.triangleCount).joinToString("") { """<triangle v1="${m.indices[it * 3]}" v2="${m.indices[it * 3 + 1]}" v3="${m.indices[it * 3 + 2]}"/>""" } + "</triangles></mesh>"

internal fun modelXml(objects: String, build: String) = """<?xml version="1.0" encoding="UTF-8"?>
<model unit="millimeter" xmlns="http://schemas.microsoft.com/3dmanufacturing/core/2015/02" xmlns:p="http://schemas.microsoft.com/3dmanufacturing/production/2015/06"><resources>$objects</resources><build>$build</build></model>"""

/**
 * A project as Bambu Studio and OrcaSlicer save it: "bracket", a 20 mm cube, with a 10 mm cube for each of [types],
 * whose top is 5 mm above it. With such a part merged in, the object is 25 mm high instead of 20.
 */
internal fun helperProject(vararg types: String): ByteArray {
    val small = types.indices.joinToString("") { """<object id="${it + 2}" type="other">${meshXml(Shapes.box(10f, 10f, 10f))}</object>""" }
    val components = """<component objectid="1"/>""" + types.indices.joinToString("") { """<component objectid="${it + 2}" transform="1 0 0 0 1 0 0 0 1 5 5 15"/>""" }
    val model = modelXml("""<object id="1" type="model">${meshXml(Shapes.box(20f, 20f, 20f))}</object>$small<object id="9" name="bracket" type="model"><components>$components</components></object>""",
        """<item objectid="9" transform="1 0 0 0 1 0 0 0 1 118 118 0" printable="1"/>""")
    val parts = """<part id="1" subtype="normal_part"><metadata key="name" value="body"/></part>""" + types.withIndex().joinToString("") { (i, t) -> """<part id="${i + 2}" subtype="$t"><metadata key="name" value="$t"/></part>""" }
    val config = """<?xml version="1.0" encoding="UTF-8"?>
<config><object id="9"><metadata key="name" value="bracket"/>$parts</object><plate><metadata key="plater_id" value="1"/><model_instance><metadata key="object_id" value="9"/><metadata key="instance_id" value="0"/></model_instance></plate></config>"""
    val plain = Zip.read(ThreeMf.writePlain(emptyList()))
    return Zip.write(plain.filterKeys { it != "3D/3dmodel.model" }.toList() + listOf("3D/3dmodel.model" to model.encodeToByteArray(), "Metadata/model_settings.config" to config.encodeToByteArray()))
}
