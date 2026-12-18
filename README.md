# Bigme Agenda

A Czech-language Android app that turns one CalDAV calendar into a seven-day PNG agenda for the **Bigme HiBreak** screensaver. Bigme draws the clock; the app updates the agenda. Your usual calendar app handles editing and reminders. Google Calendar and DAVx⁵ are not required.

Bigme's own calendar on the screensaver cannot show such a calendar: it lists at most two items from Bigme's calendar app, which keeps its own tasks and talks to Google Calendar directly, so calendars that DAVx⁵ syncs into Android never reach it.

## Requirements

- **HiBreak, Android 14, 824 × 1648 px**, with `com.xrz.standby` 1.13.13. The image size and space reserved for the clock are fixed; other models and firmware are untested.
- One HTTPS CalDAV **calendar collection** with username/password authentication. The server must support a Depth 1 WebDAV `PROPFIND` for ETags and the CalDAV `calendar-multiget` REPORT. The app uses the optional CalendarServer `getctag` property to detect changes. Tested with DAViCal Go.
- The app runs on API 29 or newer and targets API 34. Its interface is currently Czech.

## Setup

1. Build and install the app as described below.
2. Enter the **full collection URL**, for example `https://calendar.example.com/user/calendar/`, your username and password. Use the final HTTPS URL ending in `/`; redirects, credentials in the URL and query parameters are rejected. Press **Uložit a načíst** (Save and load).
3. After a successful load, open **Nastavení spořiče Bigme** (Bigme screensaver settings). Choose **Picture**, select only the generated file in `Pictures/BigmeAgenda`, and turn **Crop wallpaper off**. The app shows the exact filename, normally `agenda.png`.
4. **Enable Bigme's native clock and a one-minute clock refresh.** The native refresh reloads the changed image. Keep **Text display: Do not show**. Picture mode has its own fixed clock size; the larger clocks from Bigme's calendar mode are unavailable here.
5. In Android **Settings → Background App Refresh** (MediaTek DuraSpeed), enable the switch for **Bigme Agenda**. Leave the global DuraSpeed switch enabled. See the background settings below for the additional Android exemptions used on the tested phone.
6. Put the phone to sleep and check the panel. **Obnovit** (Refresh) requests a calendar fetch; the app shows the last successful fetch time.

A blank password field keeps the saved password only while the URL and username remain unchanged. Enter the password again when changing either. After reinstalling, Android may choose a filename such as `agenda (1).png`; select the new file shown by the app. Normal updates preserve the same MediaStore row, URI and path. If the app owns several such files in `Pictures/BigmeAgenda`, it keeps all of them current and shows the oldest one.

## Updates and limits

The agenda includes today and six following local calendar days, timed and all-day events, and ongoing events. Finished events disappear. A Monday-to-Sunday strip shows the current week, with today highlighted. The list can extend into the following week. Event titles use bold 60 px text, with their time on a separate 44 px line. Long titles use at most two lines; overflow is counted. The upper 420 pixels stay free for Bigme's clock. Local events and edits that your calendar app has not uploaded to CalDAV will not appear.

Bigme draws its notification cards above the picture, so they can cover the agenda. To hide these cards, open the top-right menu in Bigme's screensaver settings and turn off **Show lock screen notification**. This controls Bigme's screensaver cards; it does not disable normal Android notifications or calendar reminders. The PNG cannot rearrange the cards.

Calendar fetches and cached redraws are scheduled about every **30 minutes**, with additional cached redraws around event starts, ends and local midnight. **Android Doze and manufacturer power saving can delay them.** Exact update times are not guaranteed. The app has no minute alarm, notification service, reminders or clock of its own. Bigme refreshes its clock independently. Open the app again after force-stopping it.

If the URL and username are unchanged, failed fetches keep the last successful calendar data. Offline redraws can still hide finished events. The image marks old data when its cached range no longer covers the displayed week. A device time-zone change rebuilds the agenda from the raw cache. If that cache is unavailable, the image asks for a refresh and hides the old entries until they can be rebuilt. Unchanged visible content does not rewrite the PNG.

Saving a different URL or username clears the cached calendar resources and events. Offline redraws use only snapshots that match the saved URL and username. The previous PNG and last successful fetch time remain visible until the new source loads successfully. After upgrading from a version with unbound snapshots, the existing PNG stays visible until the first successful refresh.

The first refresh without a raw cache lists the collection and downloads its calendar resources. With a raw cache, the app checks `getctag` and keeps the cached resources if the tag is unchanged. If the tag changes or the server does not provide one, the app compares ETags and downloads new and changed resources. A listing must identify the calendar itself as a collection before the app removes absent resources. Recurrences are expanded again only when the resources, the local date or the time zone change, which keeps routine refreshes within Android's CPU limit for background apps.

The app expands recurrences on the phone. It applies EXDATE and RDATE, including RDATE periods, and displays moved and retitled single occurrences. Cancelled occurrences disappear. All-day events keep their calendar dates. Recognized TZIDs use the device's time zone database, including when the resource contains an embedded VTIMEZONE. An unknown TZID is interpreted in the current device time zone.

The app limits each decompressed response to 2 MiB and splits multiget batches that exceed that limit or receive HTTP 413. The collection is limited to 20,000 resources and 8 MiB of raw calendar data and cache metadata, counted as resources are accepted. A failed or incomplete CalDAV response, an oversized single resource or a collection over the limit preserves the last successful agenda and reports the failure in the app.

The expansion window holds up to 4,000 occurrences. Each recurrence rule has a budget of 100,000 steps, including estimated intervals skipped while seeking past history. The app skips series that exceed the budget, malformed resources and unsupported series such as legacy EXRULE or `RECURRENCE-ID;RANGE=THISANDFUTURE`. The image shows how many were skipped alongside the available agenda.

Existing-image writes through MediaStore are **not atomic for Bigme's direct file reader**. A reader can briefly encounter an incomplete write; the app keeps a private last-good copy for recovery. Updates keep the existing image published. Only a newly created image is hidden as pending until its first write finishes.

After a restart, Android can rebuild its media index. For a while it then hides the published image, or lists it without its folder and name. The app retries later instead of creating another file that Bigme would not show. Opening the app recreates a deleted or trashed image from the cached agenda at once; background updates recreate it after an hour of absence.

The version 1.1 repair was verified on a HiBreak with real CalDAV loading, stable-file updates, unchanged-output handling, and the sleeping panel with Bigme's native clock. The version 1.2 week strip was also confirmed on the panel. A controlled background job completed while the phone was asleep. Long-term battery use, restart persistence and ordinary update timing during prolonged idle remain untested.

## Background settings and recovery

On the tested HiBreak, **Background App Refresh** is DuraSpeed's per-app allowlist. Enable Bigme Agenda there and recheck it after an app update. The phone also has these two exemptions, set through an authorized ADB connection:

```sh
adb shell dumpsys deviceidle whitelist +one.jiri.bigmeagenda
adb shell cmd appops set one.jiri.bigmeagenda RUN_ANY_IN_BACKGROUND allow
```

These settings apply only to Bigme Agenda and leave global power management enabled. They reduce background restrictions but do not guarantee exact scheduling. A force-stopped app must still be opened again.

If Bigme shows its stock logo instead of the agenda, open Bigme Agenda and press **Obnovit**. Check that the filename shown by the app is still the single image selected in Picture mode. Version 1.0 temporarily marked an existing image as pending during every update. If its process stopped at that point, Android hid and renamed the selected file. Version 1.1 and later avoid that pending state for existing images and recover an already hidden image from the private last-good copy on the next successful app run. If the screensaver keeps showing an old day, an earlier version may have created a second file such as `agenda (1).png` during a restart and stopped updating the selected one. Version 1.4 updates every such file again.

## Recent changes

- **1.4:** the app no longer creates a second image while Android rebuilds its media index after a restart, and it keeps all existing copies current. Unchanged calendars reuse the day's expanded agenda instead of expanding every refresh, which had made Android stop the app for excessive background CPU use.
- **1.3:** local recurrence expansion honors edits, cancellations and extra occurrences on DAViCal Go. Refreshes fetch only changed resources, and unreadable series are counted on the image.
- **1.2:** larger event titles, times below titles, and a week strip inspired by KashCal's agenda layout. The reserved area for Bigme's native clock is unchanged.
- **1.1:** existing images stay published during updates, with recovery for a pending image left by an interrupted older update. Background setup is documented above.

## Privacy

The app reads CalDAV using `PROPFIND` and `REPORT`. It does not modify calendars, write Android CalendarProvider, or read another calendar app's private database. It does not request calendar, contacts or broad media/storage access. Android WorkManager supplies network-state, wake-lock and boot scheduling permissions in addition to Internet access.

Credentials, raw calendar resources with their hrefs and validators (including historical events), and the expanded agenda are encrypted with an Android Keystore key and excluded from backups. HTTPS uses normal certificate and hostname checks, and the app blocks redirects. There is no analytics or event/credential logging.

**The generated PNG is shared media:** event titles can be seen in the gallery and on the locked phone. A recovery copy is also stored privately by the app.

## Build and test

Use **JDK 17**, Android SDK platform **35** and Build Tools **35.0.0**. Install Android SDK Platform-Tools for the `adb` command below. Set `ANDROID_HOME`, or provide an untracked `local.properties` with `sdk.dir`. The first build needs Internet access to download Gradle and dependencies.

```sh
./gradlew --project-cache-dir .ai/gradle-project :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install .ai/build/app/outputs/apk/debug/app-debug.apk
```

Application ID: `one.jiri.bigmeagenda`. Build outputs and reports go to `.ai/build/`. The debug APK is for local installation; keep the same signing key when updating an existing installation.

Tests use synthetic calendars, local HTTPS servers and Robolectric. They do not need an account, phone or emulator. Coverage includes incremental refreshes, recurrence exceptions, time zones and DST, XML/TLS failures, rendering, cache migration, cancelled boundary work and recovery of a stable MediaStore image, including one that MediaStore hides or duplicates.

## License

Copyright (C) 2026 Jiří Němec. Licensed under **GPL-3.0-or-later**; see [LICENSE](LICENSE). Third-party notices and licenses are in [app/src/main/assets/licenses](app/src/main/assets/licenses).

Developed with AI assistance.
