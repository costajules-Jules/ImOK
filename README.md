# IOK - I'm OK (Android app)

Sends SMS alerts straight from the phone's own SIM. No Twilio, no server, no internet needed for the SMS.

- I'M OK button (also on the notification and the lock screen)
- EMERGENCY button (hold 2 seconds)
- Check-in beep every N minutes (default 30). No I'M OK within the answer time (default 2 min) -> SMS alert
- Fall detection: siren and countdown (default 30 s), then SMS alert
- SMS to primary number, plus backup (always, or only if the primary fails)
- SMS includes a Google Maps link to your position and the battery level
- After an alert, pressing I'M OK sends an "all clear" SMS
- Keeps working in the background and with the screen off
- FULL (fullscreen) and QUIT (stops everything) buttons

## Getting the APK (no Android Studio needed)

1. On github.com, create a new **private** repository, e.g. `iok-android`.
2. Upload everything in this folder: on the empty repository page click **uploading an existing file**,
   then drag in all the files and folders, including the `.github` folder. Click **Commit changes**.
   - If the `.github` folder didn't come along (Windows sometimes hides it): click **Add file > Create new file**,
     type the name `.github/workflows/build.yml`, paste in the contents of that file, and commit.
3. Click the **Actions** tab. A build called "Build IOK APK" starts by itself and takes about 3 to 6 minutes.
4. When it shows a green tick, click on it. At the bottom under **Artifacts**, click **IOK-apk** to download a zip.
   Inside is `IOK.apk`.
5. If the build shows a red X: click it, click **build**, scroll to the red error lines, and paste them to Claude.

## Installing on the phone

1. Copy `IOK.apk` to the phone (USB, Google Drive, WhatsApp to yourself, ...) and tap it.
2. Android asks to allow installs from that app (Files, Chrome, ...) - allow it, then **Install**.
   If Play Protect warns about an unknown app, choose **Install anyway** (it is your own app).
3. Open IOK and allow **SMS**, **Location** and **Notifications**.
4. SETTINGS: name, primary and backup numbers, timer, fall detection. SAVE.
5. In SETTINGS also press **RUN IN BACKGROUND** (allow) and **ALERTS OVER LOCK SCREEN** (switch on).
6. Press **SEND TEST SMS**, then **START MONITORING**.

New versions install over the old one; your settings are kept.

## Good to know
- The beeps use the **alarm** volume. IOK raises it to at least 60% for a check-in and to full for a fall.
- SMS cost your normal SMS rate (or come out of your SMS bundle).
- "Sent" means the network accepted the SMS. The app retries every 60 s if there is no signal.
- Some phones are very aggressive about killing background apps. If IOK stops by itself, look in
  Settings > Apps > IOK > Battery and set it to "Unrestricted".
- Back button just hides IOK; it keeps running. Only QUIT stops it.
