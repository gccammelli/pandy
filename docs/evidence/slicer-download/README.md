# Slicer download and Thingiverse prints

OnePlus 3 test phone (Android 9), testbed builds: "before" is a 1.5.10 build without this change, "after" the same version
with it. A test build can't use the published add-on (another package name and key), so a test build of the add-on (170 MB)
was served from a computer over USB at a limited speed. Nothing was printed. Status bars and the phone's own file names are
cropped out.

## Slicer download

- [Before](download-before.png): 7% downloaded, the Models tab opened, and back on Studio the download is gone.
- [After](download-after.png): 7% before, 13% on return, over the same connection.
- [After: broken connection and a dismissed install question](resume-and-install-again.png), from left to right: the
  server was stopped while Pandy was in the background, and on return the download goes on from where it stopped; Android's
  question; **Install again** after it was cancelled; Android asks again, without a new download.

With Pandy in the background for 90 seconds, Android did not cut the connection and the download went on.

## Thingiverse

The site asks to log in after **Print**; "Download as a guest" is chosen after a while.

- [Before](thingiverse-print-before-save-bar.png): after more than 20 seconds, Android's save dialog opens instead of the print sheet.
- [After](thingiverse-print-after.png): after 33 seconds, the print sheet opens.
- [After: a plain download](thingiverse-plain-download-save-bar.png): **Print**, the question closed, then the site's own
  **Download** as a guest. The file is only offered for saving.

## Checked later, without screenshots

With later versions of this change: **Cancel** while the server is silent closes the connection within a second, and a new download goes
on where the old one stopped; **Cancel** and **Not now** on the update card; both Thingiverse cases again; and a
tab of the page pressed after **Print**, which leaves the print waiting.

## Not tested on a phone

Android itself cutting the network, downloading from GitHub, logging in at Thingiverse, Printables, and iOS.
