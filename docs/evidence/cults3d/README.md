# Cults3D

Android 9, WebView from Chrome 138, debug build, 26 December 2026.

- `before.png`: the site menu before this change: MakerWorld, Thingiverse and Printables.
- `after-menu.png`: the site menu with Cults3D.
- `after-site.png`: Cults3D in the Models tab. The site first showed its "Performing security verification" page, which went
  away by itself within a minute; the site's cookie notice was closed with its X.

Also checked on the phone: scrolling, a category, the search and free models' pages all stay inside Pandy, and the model pages have
no Pandy Print button. Cults3D's own Download needs an account: signed out, it opens Cults3D's log-in page
(`cults3d.com/en/log-in-choice`), also inside Pandy. That page offers email, Google, Facebook, Apple, Yahoo and GitHub. Google's
sign-in (`accounts.google.com`) stayed inside Pandy and returned to the model.

A real download, 27 December 2026, signed in: a free model with one file. Download opened Cults3D's page for that download, and
"Download all" there gave the STL itself (not a ZIP) from `downloader.cults3d.com`. Pandy saved it under its own name; the
file is a complete binary STL (117,084 bytes, 2,340 triangles).

The cookie notice, 27 December 2026, as a first visit and signed out: Pandy runs no script on Cults3D, so it leaves the notice to the
person. All of it can be reached: the X, "Agree", and "More options" with "Reject all". After "Reject all" the notice stayed away
and browsing worked.

Not covered here: a model with several files or a ZIP (saving a ZIP is covered by a unit test only), Cults3D's "mirror links", and
the email, Facebook, Apple, Yahoo and GitHub sign-ins; Yahoo's and GitHub's pages are not on Pandy's list, so they would open in
the browser. iOS was not tested.
