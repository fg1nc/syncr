# Icons

Two identical folders, one turned over: the same content in two places.

| Drawing | Where it goes |
| --- | --- |
| `app.svg` | The macOS app, `SyncrTray.exe` from 32 pixels up, and the Linux application entry |
| `app-16.svg` | The macOS app at 16 pixels |
| `menu/<state>.svg` | The macOS menu bar, one drawing per state |
| `tray/<state>.svg` | The Windows notification area, the Linux tray, and `SyncrTray.exe` below 32 pixels |

A state is told by the shape of its badge, never by colour alone. The words that go with it are in the
programs: the tooltip and the first line of the menu, and what VoiceOver reads on macOS.

The small drawings sit on the pixel grid of their size. Keep edges on whole units when you change one,
and look at the result at 16 pixels. Menu bar drawings are black on transparent: macOS tints them.

## Regenerate the image files

`render.cjs` writes the `.icns`, `.ico` and `.png` files the builds use. It needs a Mac, Chrome and Node:

```bash
npm install --prefix /tmp/syncr-icons playwright-core@1.66.1
NODE_PATH=/tmp/syncr-icons/node_modules node icons/render.cjs
```

Commit the drawings and the files together. A state added in `menu` or `tray` also needs its name in
`DaemonStatus.swift`, or in `DesktopTray.java`, `SyncrTray.cpp` and `SyncrTray.rc`.
