# Studio: slicing on the phone

Pandy's **Studio** tab is a small plate editor: open STL and 3MF files, arrange them on the plate, pick a printer,
filament and process preset, slice, look at the layers and send the print to the selected printer. Slicing runs on the
phone itself, using the selected Bambu Studio or OrcaSlicer engine, so it needs no computer, container or cloud. Android only for
now; the tab is hidden on iOS.

```
Pandy (MIT)                                         Slicer plugin (AGPL, separate app)
  Studio tab: plate, presets, preview    ──job──▶     Bambu Studio or OrcaSlicer engine
  print: FTPS + MQTT to the printer      ◀─3MF───     io.github.gccammelli.pandy.slicer
```

## The slicer plugin

The plugin contains command-line slicers built for Android. Both Bambu Studio and OrcaSlicer are AGPL-3.0;
adding Orca does not change that license. The plugin is distributed as a separate app without a launcher icon,
which Pandy installs on request.

1. Open **Studio**. Without the plugin the tab shows **Get the slicer**.
2. Tap it. Pandy downloads the plugin from the latest
   [Pandy Slicer plugin release](https://github.com/gccammelli/pandy-slicer-plugin/releases), checks it and hands it to Android's
   installer. Android asks once whether Pandy may install apps, then asks to confirm the install.
3. Back in Pandy the tab becomes the editor.

Before anything is installed Pandy checks that the file is the size and has the SHA-256 the release publishes, that it
is the slicer package and that it is signed with the same key as this Pandy. A file that fails any check is deleted
and not offered for installing.

The download goes on while you use Pandy's other tabs, and **Cancel** stops it. If you leave Pandy, Android may cut the
connection after a while: the download then goes on from where it stopped when you come back. Android's question also
waits until Pandy is on the screen. If you dismiss that question, **Install again** uses the downloaded file once it has
passed all the checks again.

Pandy only ever talks to a plugin signed with its own key, and the plugin only answers apps signed with that key
(an Android `signature` permission). A Pandy built from source therefore needs a plugin built from source with the
same key; the plugin from the releases works with Pandy from the releases.

**Updates.** When Studio opens, Pandy reads the latest release once (nothing runs in the background, and offline it
just skips the check). If that release is newer than the installed plugin, Studio's first screen shows **Update the
slicer**; a slice the installed plugin is too old for (High Flow nozzles need a plugin newer than 0.1.4) offers the
same button. The update goes through exactly the checks above, and Android asks to confirm it.

To remove it, uninstall **Pandy Slicer** in Android's app settings. Pandy keeps working; Studio shows **Get the
slicer** again.

## Using it

* **One project at a time**: Studio's first screen asks what you are printing. **Open a file** starts a project from an
  STL model or a 3MF project; **Recently opened** lists the last five files you opened (copies kept on the phone, up to
  20 MB each) and opens one again with a tap; the samples (Benchy, Pandy the panda, a gear and a cube) are there when you have nothing to print yet. With a project
  open, the screen shows it ("3 models on 2 plates"): **Continue** goes back to its plates, **Add a model** (or **Add**
  on the plate, or a sample) adds to it, and **Open another** or a recent file replaces it, after saying so: projects
  can't be saved yet, and the open one stays until the new file has opened. **Open with › Pandy Studio** (or Share) on
  an STL or 3MF file in any other app asks whether to **Replace the project** or **Add to the project** when one is
  open. A big file can take a while to open: Studio says which one it is opening, and **Cancel** leaves the project
  as it was. Files up to 100 MB (400 MB unpacked). The **Printer** row also shows the connected printer's state.
* **Slicing engine**: choose an installed engine on Studio's home screen. Switching keeps model geometry and
  placement, reloads profiles, and resets print settings, filaments, assignments and the preview. **Reload profiles**
  refreshes the current engine after a plugin update and performs the same reset. The choice is remembered; if that engine is no longer
  installed, Studio opens on the plugin's default engine.
* **Presets**: the selected engine's printer, filament and process presets, read from the plugin. A new plate starts on the
  printer selected in Pandy.
* **Filament**: the sheet starts with the spools loaded on the connected printer, whichever model it is: the AMS slots
  (an H3C's tools), then the external spools as set on the printer (**Ext**). Picking one takes its colour and its own
  profile in the selected engine. A spool whose filament the engine has no profile for (a custom one, say) is sliced
  with the generic profile of its material, and the sheet says so; without one it can't be picked. The print sheet
  then starts with that spool; if it is no longer loaded, or was swapped, it asks for another one before printing. The
  spools show only while Studio slices for the connected printer's model. All other filaments are listed below them.
* **Filament settings**: in a filament's sheet, opens what the selected engine lets one change for it: temperatures,
  flow, cooling and so on, the ones people change most on the first page. Temperatures end where Pandy's check before
  printing would refuse them, and one outside the range the filament is made for is pointed out. A change is for this
  filament on this plate; on a printer whose nozzles have values of their own (Standard, High Flow) it is for the nozzle
  types in use. An orange dot marks a filament with changes that aren't saved.
  * **Save as preset** keeps them under a name. Your presets are on this device, for the engine and the slicer's preset
    they were made from, so they show for the printers and nozzle sizes that one is for. When another printer needs
    another preset, changes made for the old one are dropped and Studio says so.
  * Picking a loaded spool never chooses one of your presets for you. If it holds the filament the plate already has,
    that filament's settings stay.
  * Different settings for several filaments need a slicer add-on that takes them; with an older one Studio asks for the
    update.
  * Not offered: the filament's type and G-code, settings for parts the printer lacks, and those the engine would ignore
    or the add-on doesn't take (retraction for one filament; with OrcaSlicer, the chamber temperature of presets that
    carry its old name, such as the H2D's). Model prints, which slice without the editor, don't use your presets.
* **Several filaments**: **+ Filament** adds another one, up to 16. Tap an object, then the numbered colour it should
  print with; tap a filament's chip to change or remove it. Changing a colour drops the slice, because the slicer works
  out from the colours how much to flush. A plate that changes filaments needs a **prime tower** at the back left. It
  gets wider with more filaments and thinner layers and isn't shown on the plate. If an object stands in its way, or it
  doesn't fit, the plate can't be printed: the slice fails, or its preview says so instead of offering to print.
  * On a printer with two nozzles the filament sheet also sets the **Nozzle**: Left, Right or Auto. With Auto, a filament
    goes to the nozzle its spool's AMS feeds, one without that goes with the first filament whose nozzle is known, and
    when none is known the slicer decides.
  * Bambu Studio's command line doesn't refuse filaments whose temperatures don't go together, such as PLA with ABS, so
    Studio does. OrcaSlicer refuses them itself, PLA with PETG HF too.
  * The print sheet gives every filament a spool of its own and shows which. All of them must come from an AMS, and on
    two nozzles from one that feeds the nozzle the plate was sliced for. If Pandy doesn't know which nozzle an AMS feeds,
    it doesn't print.
  * This needs a slicer plugin newer than 0.1.13; Studio offers the update when it is missing.
* **Printer** and **Nozzle** are chosen separately. The printers are the ones the selected engine has profiles for; if
  the connected printer isn't among them, the printer sheet says so. The nozzle sheet sets the size (the profiles have
  one size for all of a printer's nozzles) and, where the profile has a choice, the flow type of each nozzle. A choice
  made there replaces what the connected printer reports until its nozzles change, another preset is chosen, or an
  engine is selected whose profile doesn't have that flow type. A type chosen for a size the printer doesn't have yet
  stays when nozzles of that size are fitted; the nozzle sheet says so if the printer then reports another type.
* **Layer heights** (tap an object, then its **Uniform** button): each object can have its own layer heights, as
  with Bambu Studio's and OrcaSlicer's variable layer height tool:
  * **Adaptive**: thin layers where the surface is close to flat, thick ones on upright walls. **Quality** goes from
    the fastest the printer allows to the finest; **Smoothing** evens out sudden changes over up to ten layers, and
    **Keep the finest layers** stops it from thickening them.
  * **Height ranges**: layers of a set height between two heights (for example 0.1 mm for a detailed band). A range
    wins over adaptive heights, and its layers are never thicker than asked, unless the printer's limits can't split
    it (a range a few tenths of a millimetre from another boundary): then the sheet says which layers are thicker.
  * The chart shows the result, bed to top, with the printer's limits. Every layer stays within what the printer's
    nozzles allow, the first layer is the process's, a layer ends exactly on the object's top, and a layer boundary
    lands on flat steps and range ends where the limits allow it.
  * **Use these on every object of the plate** copies the settings; **Reset to uniform layers** goes back to the
    process's layer height.
  * Objects print each with their own layers. With a **prime tower** (objects or supports in different filaments) the
    slicers need the same layers on every object, so the plate prints one shared stack, as fine at each height as the
    finest object needs; each object ends within half a layer of its top, as uniform layers do. This works by layer
    and by object.
  * Pandy checks before slicing: a range outside the printer's limits, a first layer outside them, organic tree
    supports (the slicers don't allow variable layers with them), and on OrcaSlicer a filament's Z shrinkage
    compensation stop the slice with what to change. After slicing it checks that every planned layer is in the file.
  * Layer heights are read from 3MF files made by Bambu Studio and OrcaSlicer (their height profile and height
    ranges) and written with every slice, with Pandy's own settings alongside.
* **Turning an object**: tap it, then
  * **Rotate** turns it about the bed's X, Y or Z axis: with the slider, by 45 or 90 degrees, or by an angle you type
    (tap the number), to a tenth of a degree. The number is how far it has turned since you chose the axis.
  * **Lay on face** marks the sides it can stand on in blue (the object turns grey meanwhile); tap the one that should lie on the plate. As in the desktop
    slicers these are the sides of its outer shape, so four feet or the rim of a cup make one side. A ball has
    none.
  * **Auto orient** turns it the way it prints with the least support and a good footing. It counts surfaces flatter than
    the process's support threshold angle (30° when the slicer chooses it). This is Pandy's own reckoning, the same with
    both engines, and not always the side Bambu Studio or OrcaSlicer would choose. An object that already stands well
    stays as it is. With no object selected, **Auto orient** does every object on the plate and then arranges them. A selected object stays where it is; if it no longer
    fits there, the plate is arranged and Studio says so.
  * The object stays in the same place on the plate, with its lowest point on it. Adaptive layers are worked out again;
    a layer height profile that came with a file no longer fits once the object is tipped, so it isn't used until the
    object stands as it did. Arrange leaves room for a turned object's whole width and depth, and objects are checked
    against the plate's edges and the X1's no-go corner as they are turned.
* **Slice**, then **Preview** shows the layers, time and filament. While a plate is being sliced it is locked: the
  view still turns and zooms, but objects and settings stay as they are until slicing ends or you tap **Cancel**. Moving
  an object afterwards drops the result, so slice again. A plate for the connected printer is sliced for the
  nozzles it reports: with a High Flow (or TPU or E3D High Flow) nozzle, Studio shows "HF" next to the nozzle size and the
  slicer uses that nozzle's settings, as Bambu Studio does after syncing the printer. The printer refuses a file sliced
  for other nozzles, so the print sheet does too, and asks to slice again. This needs a slicer plugin newer
  than 0.1.4; an older one says so instead of slicing for Standard nozzles. In Home Assistant mode an E3D High Flow nozzle
  looks like a standard one (the integration names them alike), so for it connect Pandy to the printer directly
  over LAN without a Home Assistant connection (Pandy falls back to Home Assistant when the direct connection fails),
  which leaves out the Home Assistant features. The H2C's
  nozzle rack isn't handled yet: Studio slices it for Standard nozzles and the print sheet doesn't check them.
* Objects print where they stand on the plate, turned as shown. Slicer plugins up to 0.1.8 rearranged them; Studio
  compares the sliced file with the plate and says so above **Print**, which still prints what the preview shows.
* **Print** opens Pandy's print sheet: the printer, which loaded spool each filament uses, and the usual options.
  When a spool holds another material than the plate was sliced for, Pandy names both and asks before it prints.
  Nothing is sent until you confirm there. The printer must be online, idle and reachable on the LAN
  ([LAN Only and Developer Mode](setup.md)), as for every other print Pandy starts.

## Printing one object after another

**Print settings › Others › Print sequence › By object** prints each object to its full height before starting the
next, instead of all of them layer by layer (the default). The toolhead then moves low beside objects that are already
finished, so Studio checks the plate first, as Bambu Studio does, and refuses to slice a plate that would collide:

* Objects must stand apart by the toolhead's reach for that printer, less 0.2 mm as in Bambu Studio (68 mm on an X1,
  P1 or P1S, 72 mm on a P2S, 73 mm on an A1 or A1 mini, 96 mm on an H2D), more with a skirt round each object or a
  brim. Objects all lower than the nozzle (about 4 mm) only need the nozzle's own room.
* Objects print in the plate's order. Every object but the last must be lower than the toolhead (90 mm on an X1), and
  lower than the gantry rod (34 mm on an X1) when an object printed after it is level with it front to back. Bambu
  Studio and OrcaSlicer judge "level" differently (on an X1 within 33 and 34 mm, on an A1 within 56.5 and 36.5 mm);
  Studio uses the wider, whichever engine slices.
* **Arrange** spaces the objects out by the toolhead's reach and puts them in order of height, the tallest last.
* The X1's first-layer scan is turned off for these plates: it would run between objects, moving the head where
  nothing checks it. A sliced project that still scans between objects is refused.

Every sliced file is then checked again, without trusting the slicer; the preview names any problem and **Print**
stays off: Pandy follows each move in the G-code and refuses the file if the nozzle, the toolhead, the gantry rod or a
command the printer carries out on its own (a tool change, homing, a scan) would reach anything already printed. The
same check runs for model prints from MakerWorld, Thingiverse, Printables and Cults3D sliced on the phone. Files that Pandy
Slicer slices on a server go from the server to the printer and do not have this check yet; the engine's own by-object
check still applies there. Bambu Studio's own check leaves brims out; Pandy's does not, so a plate Bambu Studio
accepts with brims nearly touching the toolhead's reach can be refused here.

## MakerWorld, Thingiverse, Printables and Cults3D

Models from the **Models** tab use the phone plugin by default on supported Android phones when it is installed.
**Me › Settings › Slicer for model prints › Slicer plugin on this phone** is on by default; turn it off to use
[Pandy Slicer](https://github.com/gccammelli/pandy-slicer) on a server. If the plugin is not installed and a server is
set up, Pandy uses the server. Pandy Slicer is the option for iOS, phones the plugin does not support, or slicing on a
server. If the plugin is not installed and no server is set up, the print sheet offers **Get the slicer**. Model prints
on the phone always use the plugin's Bambu Studio engine (the Bambu server adapter). Choosing Orca in Studio only
affects Studio's plate editor.

Advanced slicer settings work with both slicers; the **Pandy Slicer 1.5.0 or later** requirement applies only to the
server option. See [model printing](slicer.md) for details.

## Comparison with desktop slicers

Each engine is built from its pinned upstream source and compared with its matching official desktop release.
The Bambu matrix covers 440 model and setting combinations and distinguishes exact matches, observed run-to-run
variation, support-only changes, acceptable toolpath differences and expected refusals. See the
[equivalence report](https://github.com/gccammelli/pandy-slicer-plugin/blob/main/docs/equivalence/README.md).
Orca has its own build and test evidence; Bambu's results do not establish Orca equivalence. The engine and profile
hashes are available under **Slicing engine › About this engine**.

Slicing is slower than on a computer: seconds for a small part, minutes for a full plate on an older phone.

## Limits

* One plate, whole objects: no painting, modifiers or cutting. The only per-object settings are the filament and layer heights.
* A 3MF project opens in the editor as its plates of solid objects. Its own print settings, painting and filaments are
  not kept, and neither are **parts that aren't solid**: negative parts, modifiers, support blockers and support
  enforcers. Studio never prints those as plastic. It names them when the project is opened, and offers:
  * **Print the whole project**: the print sheet the Models tab uses, which slices the original project with them, with
    Bambu Studio ([details](slicer.md)). Not for OrcaSlicer's seam parts, PrusaSlicer's helper parts, and objects with
    several copies in a file that another program wrote: Bambu Studio's command line would print those parts as solid.
  * **Open without them**: the shape stays the same, and what they change or mark is lost. Not for negative parts, whose
    holes would be filled, nor when nothing solid would be left.

  A file is refused when it isn't clear which of its parts are solid, or when it uses 3MF objects of the types support,
  solidsupport or surface, which the slicers refuse too.
* A 3MF project opened from another app goes to that print sheet, which has **Open in Pandy Studio** for the editor.
* Phones with a 64-bit ARM processor, Android 8 or newer.
