# Printing models from MakerWorld, Thingiverse, Printables and Cults3D

Pandy slices models from MakerWorld, Thingiverse, Printables and Cults3D before printing them. On Android, the preferred slicer
is the phone plugin: when installed, Pandy uses it for model prints. It supports 64-bit ARM phones with Android 8 or
newer. If the plugin is not installed and a server is set up, Pandy uses **[Pandy Slicer](https://github.com/gccammelli/pandy-slicer)**:
Bambu Studio's slicer in a container, as a Home Assistant add-on or on an x86-64 computer. Use the server on iOS, on
phones the plugin does not support, or to slice on a server. The plugin is a large download; a server can be faster
than an older phone.

```
MakerWorld, Thingiverse or Printables ──3MF / STL──▶ Pandy ◀──slices──▶ slicer plugin on the phone (Android)
                                                       └──sliced file (FTPS), start the print──▶ printer

MakerWorld, Thingiverse or Printables ──3MF / STL──▶ Pandy ──3MF──▶ Pandy Slicer ──sliced file (FTPS)──▶ printer
                                                       └──── start the print (MQTT or Home Assistant) ────▶
```

The setting **Me › Settings › Slicer for model prints › Slicer plugin on this phone** is on by default. Turn it off to
use the server. If the plugin is not installed and no server is set up, the print sheet offers **Get the slicer**.

With either slicer the printer itself must be in LAN Only and Developer Mode (see below). Everything else in Pandy
(status, camera, controls, history, reprints, timelapses) works without a slicer.

## Phone plugin (Android)

Install it from the **Studio** tab with **Get the slicer**. See [Studio](studio.md) for setup details. Model prints on
the phone always use the plugin's Bambu Studio engine (the Bambu server adapter), regardless of the engine selected
for Studio's plate editor.

## Set up Pandy Slicer (server option)

The server works in every connection mode: Pandy only (Docker), Home Assistant only or Pandy + Home Assistant (the
add-on, or Docker).

**With Home Assistant** (Pandy reaches the slicer through it, so it works wherever Pandy reaches Home Assistant):

1. Install the **Pandy Slicer add-on** (one click from
   [its page](https://github.com/gccammelli/pandy-slicer#install-home-assistant-add-on)) and start it.
2. That's it: Pandy finds the add-on through its Home Assistant connection. **Me › Settings › Slicer for model
   prints › Check the add-on** confirms it answers. Pandy's Home Assistant user must be an administrator (Home
   Assistant only lets administrators reach add-ons).

```
Phone ──▶ Home Assistant ──▶ Pandy Slicer add-on ──sliced file (FTPS)──▶ printer
```

**Without Home Assistant**: run it with **Docker**
([instructions](https://github.com/gccammelli/pandy-slicer#install-docker-anywhere)), then in **Me › Settings › Slicer
for model prints** enter its address with port **8737** (for example `slicer.local:8737`) and the token if you set
one. **Save** checks it answers. An address entered here is used instead of the add-on.

### OrcaSlicer

A Pandy Slicer (1.8.1 or newer) that also has OrcaSlicer offers both under **Me › Settings › Slicer for model prints**. Bambu Studio is
the default. The Print sheet names the slicer in use.

* Pandy prints only what the chosen slicer made. With a Pandy Slicer that no longer offers OrcaSlicer, or doesn't say that
  OrcaSlicer sliced the plate, nothing prints: choose Bambu Studio there yourself.
* Designer settings OrcaSlicer has no setting for appear as warnings, and Pandy asks before it prints.
* The phone plugin prints models with Bambu Studio whichever is chosen for Pandy Slicer.

## Print a model

1. **Models** tab (tap it again, or press and hold it, to switch between MakerWorld, Thingiverse, Printables and Cults3D; on Cults3D use its own Download, see
   [Models from Cults3D](#models-from-cults3d)): open a model and tap the magenta **Print** (where MakerWorld shows "Open in Bambu Handy"; on models
   without it, Pandy's Print sits above "Download 3MF", which stays a plain download). Sign in to MakerWorld once.
2. Pandy picks the profile made for your printer when the model has one, and shows its plates with their pictures,
   the filaments and which AMS slot each uses, and Handy's options (bed leveling, flow calibration, timelapse).
   The model is sliced for the material its designer chose, so a PLA model prints at PLA temperatures from any spool.
   When the spool holds another material, Pandy names both, tells the temperatures the file gives, and asks before it
   prints. When the file or the printer doesn't name a material, it asks you to check the spool. With a Pandy Slicer or phone
   add-on that can slice for loaded spools, Pandy has the model sliced with Bambu Studio's own settings for that spool instead,
   and says so.
3. **Print**: the slicer slices the plate (about a minute), converting a profile made for another printer to yours,
   puts it on the printer, and the print starts with Bambu Studio's usual preparation.

If Bambu Studio warns about the sliced plate, such as floating regions without supports, Pandy shows its warnings before
the print starts and asks whether to **Print** or **Cancel**. The print waits for your answer. A plate without warnings
starts by itself. This needs the slicer plugin 0.1.10 or later, or Pandy Slicer 1.6.0 or later; older ones don't pass the
warnings on, so the print starts without them. It also starts without asking when the plugin couldn't read the slicer's log
to its end and found no warning in the part it read.

Pandy doesn't print a plate that has **seam parts** from OrcaSlicer, or **negative parts, modifiers, support blockers or
support enforcers** from PrusaSlicer: Bambu Studio, which slices these prints, would print them as solid plastic. So it
would for such parts of an object with several copies, in a file that neither Bambu Studio nor OrcaSlicer wrote. The sheet
names them. If no plate of the project has negative parts, **Open in Pandy Studio** opens it without them; to keep them,
slice the project on a computer with the program it was made in. The parts of Bambu Studio's and OrcaSlicer's own projects
print as they should, seam parts aside.

### Advanced slicer settings

On **Prepare to Print**, open **Advanced slicer settings** to change quality, walls and infill, support, adhesion, or
speed for this print. Each setting starts at **Profile default**: only the settings you change replace the profile's
values. Review them in the print confirmation, or reset individual settings or all of them to the profile.

These settings work with both slicers. With the server option, they need Pandy Slicer 1.5.0 or later; update the
add-on or Docker image if prompted. Pandy
Slicer checks the sliced file before printing and refuses a setting that conflicts with an object or layer-specific
setting anywhere in the model, including on another plate. Some projects from other slicers have object settings Pandy
cannot check and require the advanced settings to be reset or the model edited in Bambu Studio. Speeds can still be
limited by the filament's maximum flow. Filament temperatures, custom G-code and the rest of Bambu Studio's full
editor are not available here.

### Models from Cults3D

Cults3D's pages have no Pandy button. Use the site's own **Download** (you need a Cults3D account); when the file arrives,
Pandy asks whether to **Print** or **Save** it. **Print** opens the same print sheet as for the other sites:

- An STL or 3MF goes straight to it.
- Pandy opens a ZIP by itself. With several models inside, you pick the one to print: one model per print.
- RAR, 7z and password-protected files can only be saved: unpack them with another app. On Android you can then
  open the model in the Studio tab; on iPhone, which has no Studio tab, use another slicer.
- In a ZIP where only some files have a password, the others can still be printed.
- If a model turns out to be damaged on the print sheet, **Save** there keeps the file you downloaded.
- A download and a model in a ZIP can each be up to 64 MB, if the phone has enough memory for them.

**Save** on Android keeps the file on the phone. On iPhone it opens the share sheet: choose there where the file goes, for example
**Save to Files** or another slicer app. Closing the share sheet keeps nothing.

## When Print doesn't show

On Cults3D, Pandy asks **Print** or **Save** after you use the site's own Download (see above), if a printer is set up in Pandy.
Without a printer, and for files that can't be models, there is no question: Android saves the
download, and iPhone opens the share sheet for it.

On Thingiverse and Printables, **Print** appears when a printer is set up in Pandy. On MakerWorld, the printer must
take commands from Pandy: **LAN Only mode** and **Developer Mode** on (printer: Settings › Network, or WLAN on P1/A1).
Otherwise Pandy shows "Watching only", leaves MakerWorld as it is, and its "Open in Bambu Handy" opens Handy. If the
phone plugin is not installed and no server is set up, **Print** still opens a sheet with **Get the slicer**.

If Thingiverse asks you to log in after **Print**, choose "Download as a guest". The print sheet opens if the download starts
within ten minutes of pressing **Print**; after that the file is only saved.
If you close that question instead and press the site's own **Download**, the file is only saved.
