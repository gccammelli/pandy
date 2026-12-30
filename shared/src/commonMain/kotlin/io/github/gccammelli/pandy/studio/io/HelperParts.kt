// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.io

/**
 * What a part of an object is for when it isn't plastic to print. The slicers keep it beside the part's mesh, so read as
 * a mesh alone such a part looks as solid as any other.
 */
enum class PartKind(val label: String) {
    Negative("negative parts"),
    Modifier("modifiers"),
    SupportBlocker("support blockers"),
    SupportEnforcer("support enforcers"),
    /** OrcaSlicer's precise seam parts. Bambu Studio doesn't know them and prints them as solid. */
    Seam("seam parts"),
    /** A type Pandy doesn't know: a newer slicer's. */
    Unknown("parts of an unknown type");

    companion object {
        /** A part's type as the slicers write it; null: a solid part. */
        fun of(type: String?): PartKind? = when {
            type == null -> null
            // "0" and "ModelPart": older files.
            type in setOf("", "0", "normal_part", "ModelPart") -> null
            type == "negative_part" || type == "NegativeVolume" -> Negative
            type == "modifier_part" || type == "ParameterModifier" -> Modifier
            type == "support_blocker" || type == "SupportBlocker" -> SupportBlocker
            type == "support_enforcer" || type == "SupportEnforcer" -> SupportEnforcer
            type.startsWith("precise_seam_") -> Seam
            else -> Unknown
        }
    }
}

/**
 * The parts of a model file that aren't solid, which the editor can't keep: they are left out of the meshes, never
 * merged into them. [lostInPrint]: those that Bambu Studio's command line would take for solid ones though it knows their
 * kind: PrusaSlicer's, which it doesn't read, and those of copies ([ThreeMf.splitCopies]). [alone]: nothing solid is left
 * without them.
 */
data class HelperParts(val kinds: Set<PartKind> = emptySet(), val lostInPrint: Set<PartKind> = emptySet(), val alone: Boolean = false) {
    val isEmpty get() = kinds.isEmpty()
    /** Without them the solid parts still have the shape they print with. A negative part's holes would be filled. */
    val canBeLeftOut get() = !alone && kinds.none { it == PartKind.Negative || it == PartKind.Unknown }
    /** Those that slicing the original project (the print sheet, always with Bambu Studio) would print as solid plastic. */
    val solidInPrint get() = HelperParts(lostInPrint + kinds.filter { it == PartKind.Seam || it == PartKind.Unknown })
    /** Slicing the original project uses all of them for what they are. */
    val workInPrint get() = solidInPrint.isEmpty

    operator fun plus(other: HelperParts) = HelperParts(kinds + other.kinds, lostInPrint + other.lostInPrint)

    /** "negative parts, modifiers and support blockers" */
    override fun toString(): String = kinds.sorted().map { it.label }.let { l -> if (l.size < 2) l.joinToString() else l.dropLast(1).joinToString() + " and " + l.last() }

    companion object { val NONE = HelperParts() }
}
