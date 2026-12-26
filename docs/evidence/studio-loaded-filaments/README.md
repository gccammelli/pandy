# Studio: pick from the filaments loaded on the printer

Studio's filament sheet on the demo X1C (AMS: white and black PLA Basic, green PETG HF, slot 4 empty; an orange Generic
PLA on the external spool), rendered by `StudioTabTest` under Robolectric.

- [Before: only the full list](before.png) (the sheet as it still is without a connected printer)
- [After: the loaded spools first](after.png)
- [The print sheet starts with the spool picked in Studio, here the external one](print-sheet.png)
- [The picked spool isn't loaded any more: Print waits for another choice](spool-gone.png)
