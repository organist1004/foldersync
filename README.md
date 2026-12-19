# Sulhee FolderSync (설희 폴더싱크)

Sync a folder on your Android phone with a folder in **your own Google Drive**
— in both directions, with safeguards against deleting anything too early.

[한국어 README](README.ko.md)

There is no developer server. Files move only between your phone and your own
Google Drive.

## What it does

- **Send (phone → Drive):** watches a folder you pick (for example your
  screenshots folder) and uploads new files to a Drive folder you pick.
  The phone copy is deleted only after the upload is read back and verified
  by checksum.
- **Receive (Drive → phone):** downloads files from a Drive folder to a phone
  folder. When the same file has been received by every registered device,
  the Drive original is cleaned up automatically — never before.

Typical use: put a file in a Drive folder from your computer, and it arrives
on your phone(s); screenshots and downloads from your phone collect themselves
into Drive.

## Requirements

- Android 8.0 (API 26) or later
- Your own Google account / Google Drive

## Download

Get the latest APK from the
[Releases page](https://github.com/organist1004/foldersync/releases/latest).

FolderSync is distributed directly through GitHub, not the Play Store. When
you open the APK, Android may ask you to allow installs from that source, and
Play Protect may show a warning because the app does not come from the Play
Store. Check that you downloaded it from the official Releases page.

## Setup (about 5 minutes)

See the [setup guide](docs/setup.en.md). In short:

1. Connect your Google account once. FolderSync asks only for the
   `drive.file` permission — access to files and folders the app created or
   you picked, not your whole Drive.
2. Pick a send pair (phone folder → Drive folder) and/or a receive pair
   (Drive folder → phone folder) with the system folder picker.
   The same folder cannot be both a send and a receive folder.
3. Turn on watching. New files upload within about a minute; receiving checks
   every 15 minutes (the shortest period Android allows for periodic work),
   or immediately when you tap "Receive now".

## Safety rules

- A phone file is deleted only after its upload has been verified by checksum.
- A Drive original is deleted only after **every** registered device has
  received it and the checksum matches. If one device has not received it yet,
  the original stays.
- If anything fails, the file is kept and the failure is written to the log;
  the next pass tries again.

## Privacy

- Files go only to your own Google Drive. Nothing is sent to the developer.
- The `drive.file` permission limits access to files the app created or you
  selected.
- You can revoke access any time in your Google account's third-party access
  settings.

## Troubleshooting

- **Sync seems late** → some manufacturers restrict background apps. Use the
  in-app button to open battery settings and set FolderSync to "Unrestricted".
  The 15-minute periodic pass runs regardless.
- **Something did not sync** → open the Log tab and send the log file with
  "Send log". It says exactly what each pass saw and did.

## License

MIT. See [LICENSE](LICENSE).

## Screenshots

<p><img src="docs/screenshots/foldersync_send_public.png" width="32%" alt="Send"> <img src="docs/screenshots/foldersync_receive_public.jpg" width="32%" alt="Receive"> <img src="docs/screenshots/foldersync_log_public.png" width="32%" alt="Log"></p>

## Support

FolderSync is free. If it saves you time, you can support development with
a voluntary PayPal donation — scan the QR code. Using it never requires
paying.

<img src="assets/paypal-qr.png" width="180" alt="PayPal donation QR">

## Issues

There are two ways to send a log or report a problem:

1. **Telegram log bot (fastest)** — open
   [@sulhee_log_bot](https://t.me/sulhee_log_bot), tap **Start**, then share
   the log from the app (Log tab → Send log). Logs sent this way reach the
   developer directly, so they can be checked quickly.
2. **GitHub Issues** — you can also
   [open an issue](https://github.com/organist1004/foldersync/issues),
   and attach a log from the Log tab if you can.
