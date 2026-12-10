# Roach Plus

A lightweight Android client and browser admin panel for one remote Android box. Install the APK, tap **Lay Egg**, and grant the two Android permissions when prompted. The burner shows **Connected** after the HTTPS relay accepts its WebSocket. After its first successful connection, it keeps trying to reconnect after a network drop, with up to 30 seconds between attempts. Tap **Lay Egg** again after a reboot or if initial setup never connected.

The admin panel shows shared photos and videos in one gallery and adds items at the end as you scroll. Choose any indexed shared-media folder or set how many items to show. Older APKs can use **Find all folders** to scan file names and paths in the background. Small thumbnails load as they come into view. Downloads stream through the relay on demand. Notification Access is one Android setting for the device. The panel shows existing active notifications and updates as Android delivers them. The relay holds the feed in memory while the burner is connected. Android controls access to private app files, selected-only media, and restricted notification content. Select **Allow all** for full shared media access.

## Relay on Ubuntu

Use Python 3.11 or newer and a dedicated HTTPS hostname. The supplied APK is configured for `roachplus.tradeblackbook.org`. Point that DNS name at the VPS. Keep the existing Caddy configuration and add the separate site from [deploy/Caddyfile.example](deploy/Caddyfile.example). The example assumes Caddy can reach the host loopback address. If Caddy runs in Docker, give it a private route to the relay and set `ROACH_BIND` to the address reachable on that route. Keep port 8794 off the public internet.

From the VPS, with this checkout at `/opt/roachplus` and the private relay env file copied over:

```sh
cd /opt/roachplus
sudo python3 -m venv .venv
sudo .venv/bin/pip install -r relay/requirements.txt
sudo install -D -m 600 /path/to/roachplus-relay.env /etc/roachplus/relay.env
sudo install -m 644 deploy/roachplus.service /etc/systemd/system/roachplus.service
sudo systemctl daemon-reload
sudo systemctl enable --now roachplus.service
```

Validate and reload Caddy using the existing deployment's procedure. Open `https://roachplus.tradeblackbook.org/#YOUR_ADMIN_KEY` using `ROACH_ADMIN_KEY` from the env file. The browser exchanges the key for a session cookie and removes it from the address bar. The APK carries only `ROACH_BURNER_KEY`. Keep the env file and configured APK private.

## Build the Android APK

Use JDK 17 or newer, Gradle 8.10.2, and Android SDK 35. The APK supports Android 10 and up.

```sh
set -a
. /path/to/roachplus-relay.env
set +a
export ROACH_RELAY_URL=https://roachplus.tradeblackbook.org
gradle -p android assembleDebug
```

The sideloadable build is at `android/app/build/outputs/apk/debug/app-debug.apk`. Android may require explicit permission to install the APK and to enable Notification Access for a sideloaded app. Distribution outside this one-device setup requires a separately signed release build.

## Relay verification

```sh
python -m pip install -r relay/requirements.txt
python -m unittest discover -s relay -p 'test_*.py'
```

On the actual burner, confirm the panel shows the device online, thumbnails load, a large video downloads, and a test notification arrives from another app. Switch mobile data off and back on to check recovery. Check the connection with the screen off before relying on it unattended, since Android background behavior varies by device.

## Build in GitHub Actions

The **Roach Plus V1** workflow checks the relay and builds the APK on GitHub's runner. A regular PR produces an unconfigured test artifact. To produce a device-ready APK on a push or manual run, set the repository secret `ROACH_BURNER_KEY` to the exact value in the relay env file and the repository variable `ROACH_PACKAGE_CERT` to a PEM certificate. Set `ROACH_RELAY_URL` as a repository variable only if you are using a different hostname. The configured artifact is encrypted to the certificate because the APK itself contains the burner key.

Create a certificate and decrypt a configured artifact with OpenSSL:

```sh
umask 077
openssl req -x509 -newkey rsa:3072 -noenc -days 365 \
  -subj '/CN=Roach Plus APK packaging' -keyout apk-recipient.key -out apk-recipient.pem
# Set ROACH_PACKAGE_CERT to the contents of apk-recipient.pem.
# Download and unzip the roachplus-v1-configured build artifact, then:
openssl cms -decrypt -binary -inform DER -in RoachPlus-v1.apk.der \
  -recip apk-recipient.pem -inkey apk-recipient.key -out RoachPlus-v1.apk
```
