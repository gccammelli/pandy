# Cults3D

Android 9 (OnePlus A3003, WebView from Chrome 138, debug build), 26 December 2026.

- `before.png`: the site menu before this change: MakerWorld, Thingiverse and Printables.
- `after-menu.png`: the site menu with Cults3D.
- `after-site.png`: Cults3D in the Models tab. The site first showed its "Performing security verification" page, which went
  away by itself within a minute; the site's cookie notice was closed with its X.

Also checked on the phone: scrolling, a category and a free model's page all stay inside Pandy, and the model page has no Pandy
Print button. Cults3D's own Download needs an account: signed out, it opens Cults3D's log-in page (`cults3d.com/en/log-in-choice`),
also inside Pandy. That page offers email, Google, Facebook, Apple, Yahoo and GitHub. Google's sign-in (`accounts.google.com`)
stayed inside Pandy and returned to Cults3D.

Not covered here: a real download from Cults3D (it needs a Cults3D account), so the host and type of its files are unconfirmed;
saving a ZIP and an STL is covered by a unit test with a made-up address. The email, Facebook, Apple, Yahoo and GitHub sign-ins
were not tried; Yahoo's and GitHub's pages are not on Pandy's list, so they would open in the browser. iOS was not tested.
