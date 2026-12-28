# Checking sync from the desktop

Open **Files** or **Syncs**. The first alert takes you to the action that needs attention. Check held changes and disk space before retrying failed transfers. **Needs you** lists the rest. The counts show folders up to date out of all registered folders, pauses, unavailable folders or destinations, and distinct connected peer devices reported by the daemon. A folder may have several issues. An authenticated storage session is not a connected peer. A stopped daemon replaces the dashboard with a restart message.

In **Files**, read the delivery column for each folder. Open **Syncs** and select its name for details. Last success is the most recent successful destination check in the current session. Each destination has its own verification time. An idle folder, a completed batch or one successful route alone cannot prove that all other copies are current.

The dashboard samples available local disk space and filesystem storage separately in the background. Below 512 MiB on either volume it raises an alert. The first reading can take several seconds. Missing readings mean unknown. For history, retained data and any quota estimates, open **Storage and growth**. A remote provider may not report free space at all.

## Reading progress

* Scanning and applying can discover new work. Their bars have no fixed end. A peer can also advertise more history during a transfer.
* Each known batch shows its own remaining units and bytes. Staging counts logical files. Uploads and verification count encrypted objects, which may contain parts of a file or many files. Local retained data and storage delivery are independent. Never add progress across routes.
* Rate and approximate time left appear after at least one second and a completed unit. They measure processing of that batch, including checks of data already present. They are not network speed or a forecast for the whole sync. Fast phases can finish between two polls.
* A failed attempt drops its meter. On retry or restart the engine rechecks the durable work and measures the new pass from zero. Pending delivery remains visible until confirmed.

## Notifications

Keep the desktop icon running. On a Mac choose **Allow notifications…** in the menu bar app and approve the system prompt. Windows uses the notification area and respects quiet time. Configure delivery in the operating system. Previews never include a filename, folder, credential or provider diagnostic. Click a notification to open **Needs you** or the **Log** through a new one-use local login. With the web UI disabled, enable it before opening the dashboard.

The icon compares consecutive successful polls. An ongoing incident prompts once while the icon is running. Resolving and later reopening it can prompt again. Simultaneous events share one prompt, with attention first. Restarting the icon can remind you of outstanding work. Short incidents between polls can be missed.

Alerts include conflicts, low space, access errors, a waiting pairing request, unapproved batches, three failed polls or a destination still unavailable after a minute. A successful restore during this daemon session appears for two minutes and remains in the activity log. Denying notifications does not dismiss dashboard items. Old daemons omit progress and alerts. Update the desktop app and daemon together.

## Reproduce

Run `./gradlew :syncr-engine:test --tests '*DesktopHealthTest' :syncr-cli:installDist` then `node tools/dashboard_smoke.cjs syncr-cli/build/install/syncr/bin/syncr` with Chrome and playwright-core. The mixed dashboard fixture includes a conflict, an offline device, a paused folder, a healthy folder and a two-phase transfer. It interrupts status polling and checks the stopped view. The remaining steps use disposable local profiles. The native macOS control tests exercise alert deduplication, resolution and recurrence without displaying user notifications.
