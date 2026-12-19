# FolderSync Setup Guide — from first install to first sync (about 5 minutes)

For: anyone installing FolderSync for the first time. All you need is an Android phone and your own Google account.
FolderSync syncs folders you pick on your phone with folders in **your own Google Drive**, in both directions.
There is no developer server — files travel only between your phone and your Drive.

---

## 1. Install

1. Download the latest APK (`foldersync_v<version>.apk`) to your phone from the [Releases page](https://github.com/organist1004/foldersync/releases/latest).
2. When you open the downloaded file, Android may ask you to allow installs from that source.
   Turn on **Allow from this source** for the app you opened the file with (Chrome or your Files app).
   It is a good idea to turn it back off once the install finishes.
3. Google Play Protect may show a warning. That is expected for an app distributed
   directly through GitHub rather than the Play Store.
   Check that you downloaded it from the official release page, then install.

## 2. Connect your Google account (once)

FolderSync needs your consent once to access your Drive.
Tap the **"Check Google connection / Grant permission"** button in the app, or a folder-pick button, to start.

1. **Choose an account**: pick the Google account whose Drive you want to use.
2. **Review the consent screen**: the app requests exactly one permission —
   **"See, edit, create, and delete only the specific Google Drive files you use with this app" (drive.file)**.
   It cannot see your whole Drive. Review it and tap **Allow**.
3. Back in the app, you will see "Google permission confirmed".
   You only do this once; afterwards the app refreshes its token automatically.

> You can revoke this at any time from your Google account settings, under "Third-party access".
> Removing FolderSync there cuts off the app's Drive access completely.

## 3. Pick your folders (send & receive)

Each direction needs a folder pair: one folder on the phone and one in Drive.
Both are picked with the **Android system folder picker**.

### Send (phone → Drive)

1. **"Pick watched folder"** — choose the phone folder to upload (for example, your Screenshots folder) and allow access.
2. **"Pick Drive folder"** — choose the Drive folder that receives the files.

### Receive (Drive → phone)

1. In the Receive tab, pick the phone folder that receives files.
2. Pick the Drive folder to download from, the same way.

**Rule: the send and receive folders cannot be the same folder** — neither on the phone side nor the Drive side.
If you pick the same folder, the app stops you on the spot. This prevents files from going around in circles.

## 4. Turn on watching and run the first sync

1. In the Send tab, tap **Watch on**.
2. Tap **"Sync now"** once to check the first sync.
   If the files from the watched folder appear in the Drive folder, it worked.
3. How often it runs afterwards:
   - Send: while watching is on, the app checks about every minute and uploads new files.
     Media files such as screenshots usually go up almost immediately.
   - Receive: checks every 15 minutes (Android's minimum interval for periodic work).
     For a file you need right away, tap **"Receive now"** to check immediately.

## 5. When files are deleted (the safety rules)

- **Send**: a phone original is deleted only after the uploaded file is read back
  and its checksum (MD5) matches.
- **Receive**: a Drive original is cleaned up only after **every registered device**
  has received the same file and its checksum matches. If even one device has not
  received it yet, the original stays. Each device leaves a small receipt tag, and
  the app verifies the tags directly in Drive — you never need to refresh the
  Google Drive app.
- If a deletion fails, it is not treated as success: it is written to the log and
  retried on the next pass.

## 6. Battery settings (optional, recommended)

Depending on your phone maker's settings, background apps can be restricted so aggressively that syncs arrive late.

- Tap the app's **"Open battery optimization settings"** button to open the system list.
  Find **Sulhee FolderSync** in the list and set it to **"Unrestricted"**.
- Even without this change, the periodic sync (the 15-minute safety net) keeps running.
  Change it only if you want uploads to feel near-real-time.

## 7. If something goes wrong (action → situation → what to do)

- **You tapped "Receive now" but a new file did not come down** →
  check that the file is actually in the Drive folder and that the receive pair
  points at that folder. If it still fails, send the record from the Log tab.
- **A file is still sitting in Drive** → some device may not have received it yet.
  Open FolderSync once on your other devices and check that Google sign-in is complete.
  A device that has not finished sign-in cannot leave a receipt tag, so cleanup waits.
- **The log says Google consent was lost** → do the connection in step 2 once more.
- **You picked the wrong Drive folder** → just pick again with the folder button.
  Files already uploaded are not deleted.
- For anything else, share the log file with the app's **Send log** (Log tab).
  It is the most helpful thing you can send.

### Two ways to send a log

1. **Telegram log bot (fastest)** —
   open a chat with [@sulhee_log_bot](https://t.me/sulhee_log_bot), press **Start**,
   then share with the app's **Send log** (Log tab).
   Logs sent through the Telegram bot reach the developer directly, so they get checked quickly.
2. **GitHub Issues** —
   you can also use [the FolderSync repository's Issues](https://github.com/organist1004/foldersync/issues).
   Please attach the log file.

---

*FolderSync uses only your own Google Drive. No file is ever sent to the developer.*
