// SPDX-License-Identifier: MIT
// Copyright (c) Giancarlo Cammelli
package io.github.gccammelli.pandy.studio.ui

import io.github.gccammelli.pandy.Printer
import io.github.gccammelli.pandy.Spool
import io.github.gccammelli.pandy.alikeMaterial
import io.github.gccammelli.pandy.externalBadge
import io.github.gccammelli.pandy.externalTray
import io.github.gccammelli.pandy.printerPreset
import io.github.gccammelli.pandy.studio.slicer.Preset
import io.github.gccammelli.pandy.studio.slicer.PrinterModel
import io.github.gccammelli.pandy.studio.studio.SpoolSource
import io.github.gccammelli.pandy.studio.studio.Studio
import io.github.gccammelli.pandy.trayId
import io.github.gccammelli.pandy.trayNozzles

/**
 * A spool on the connected printer, offered in Studio's filament sheet. [label]: its place as the print sheet names it,
 * shortened ("A1", "HT A", "Ext"). [preset]: the engine's profile to slice it with, or null when the chosen printer has none for it.
 * [exact]: that is the filament's own profile, not the generic one of its material.
 */
data class LoadedFilament(val label: String, val spool: Spool, val source: SpoolSource, val preset: Preset?, val exact: Boolean)

/** What a tray holds now, to tell later whether it is still the same spool. */
fun Printer.spoolSource(tray: Int, s: Spool) = SpoolSource(serial, tray, s.type, s.color, s.filamentId.orEmpty(),
    if (isDualNozzle) trayNozzles(tray)?.singleOrNull() else null)

/** Every spool on the printer whose filament it knows, with its place's name and tray id: AMS, AMS HT, then external. */
private fun Printer.labelledSpools(): List<Triple<String, Int, Spool>> =
    (ams.flatMap { (a, spools) -> spools.mapIndexedNotNull { i, s -> s?.let { Triple(trayLabel(a.trayId(i)).removePrefix("AMS "), a.trayId(i), it) } } }.sortedBy { it.second } +
        external.map { Triple(externalBadge(it.slot), it.externalTray, it) })
        .filter { (_, _, s) -> s.known && s.type != "?" } // "?" is a spool nobody has set up yet

/** Whether Studio's chosen printer is [p]'s model: another model has its own filament profiles, and can't print the plate. */
fun slicesFor(studio: Studio, p: Printer): Boolean = studio.model != null && studio.model == modelOf(studio, p)

/** [p]'s model among the engine's printers, whatever nozzle it has, or null when the engine has no profile for it. */
internal fun modelOf(studio: Studio, p: Printer): PrinterModel? =
    printerPreset(p.model, null).removeSuffix(" 0.4 nozzle").let { name -> studio.printers.firstOrNull { it.model == name } }

/** The spools loaded on [p], for Studio's filament sheet; empty when Studio slices for another model or [p] is offline. */
fun loadedFilaments(studio: Studio, p: Printer): List<LoadedFilament> = if (!p.online || !slicesFor(studio, p)) emptyList() else
    p.labelledSpools().map { (label, tray, s) ->
        // An ID and a material that contradict each other were set by another program: the material decides, as it does for the temperatures.
        val own = studio.filamentChoices.firstOrNull { s.filamentId?.isNotBlank() == true && studio.library?.printerFilamentId(it) == s.filamentId && alikeMaterial(it.string("filament_type"), s.type) }
        LoadedFilament(label, s, p.spoolSource(tray, s), own ?: genericFor(studio.filamentChoices, s.type), own != null)
    }

/** Why the spools loaded on [p] aren't offered, or null when they are, or when it has none. */
internal fun spoolsHint(studio: Studio, p: Printer): String? {
    if (!p.online || slicesFor(studio, p) || studio.printers.isEmpty() || p.labelledSpools().isEmpty()) return null
    val model = modelOf(studio, p) ?: return "${studio.engine?.name ?: "This engine"} has no profiles for the ${p.model}, so the filaments loaded on ${p.name} can't be used here."
    return "To pick from the filaments loaded on ${p.name}, choose the ${model.displayName} as the printer."
}

/**
 * The generic profile for a material, as Bambu Studio falls back to when it doesn't know a spool's filament (a custom
 * profile, or one the printer has no settings for). Unlike Bambu Studio, never a profile of another material: its
 * temperatures would be wrong.
 */
internal fun genericFor(choices: List<Preset>, type: String): Preset? {
    val generic = choices.filter { it.name.startsWith("Generic ") }
    return generic.firstOrNull { it.name.substringBefore(" @").equals("Generic $type", ignoreCase = true) }
        ?: generic.firstOrNull { it.string("filament_type").equals(type, ignoreCase = true) }
}

/**
 * The spools of [p] the plate's filaments were picked from in Studio (by index in [StudioPrint.filaments]), as the print
 * sheet's first choice. One that isn't in its tray now is kept, so that the sheet asks ([lostPicks]) instead of
 * printing from another spool. Filaments picked on another printer are matched as usual.
 */
fun studioPicks(print: StudioPrint, p: Printer): Map<Int, PickedSpool> =
    print.spools.filterValues { it.printer == p.serial }.mapValues { (_, s) -> PickedSpool(s.tray, s.type, s.color, s.filamentId) }
