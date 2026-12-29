# Printing from Cults3D downloads

Android 9, WebView from Chrome 138, debug build, 27 December 2026.

- `choice.png`: a file has arrived from Cults3D, and Pandy asks whether to print or save it.
- `zip-list.png`: Print on a ZIP with several models.
- `print-sheet.png`: the picked model on the usual print sheet.

The screenshots show a made-up ZIP, handed to the app by a test build.

A real download, signed in: a free Cults3D model with 26 STL files came as one ZIP (5 MB, `application/zip`, a plain `filename=`)
from `download.cults3d.com`. Pandy asked, listed the models, and opened the picked one on the print sheet. Save with the same file kept
the ZIP whole, under its own name.

An STL out of the made-up ZIP, wrapped by Pandy, was sliced on a computer with the command lines of Bambu Studio 02.09.02.65 and
OrcaSlicer 2.5.4 (the versions in the add-on), and of 02.08.02.61 and 2.5.0. Model prints on the phone use the Bambu Studio engine.

Not covered here: nothing was sliced on the phone or sent to a printer. iOS was not tested. Password-protected, damaged, RAR and 7z
files are covered by unit tests only.
