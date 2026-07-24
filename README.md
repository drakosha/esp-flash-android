# esp-flash-android

Flash Espressif chips from an Android phone over USB OTG. No PC, no cables to a
laptop, no Python. Pick the binaries, tap Flash.

[Русская версия](README.ru.md)

The app is a thin Kotlin shell around [esptool-js](https://github.com/espressif/esptool-js)
running in a WebView: Espressif's own flasher implementation talks the esptool
protocol, and the Kotlin side only owns the USB port via
[usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android).

## Why this exists

Espressif's own answer for Android is Chrome plus `web-serial-polyfill` — a
browser tab, which is awkward when you hand a board to someone in the field.
There are closed-source flashers on Play Store. What was missing is an
open-source native wrapper you can fork and ship with your own firmware baked in.

It also carries one fix that is not obvious and not documented anywhere:
**usb-serial-for-android opens the port with DTR and RTS low, and an ESP32-S3 in
USB-Serial/JTAG mode will not read its OUT endpoint while DTR is low.** Every
write times out with `SerialTimeoutException ... rc=-1`, the SYNC packet never
reaches the chip, and esptool gives up with `Failed to connect with the device`.
Desktop esptool never hits this because pyserial raises both lines when it opens
a port. Two lines in `UsbSerialManager.connect()` are the whole fix — without
them nothing works at all, which is a long evening to rediscover.

## Two modes

**Generic** — the default. Pick a chip layout preset, point each partition at a
`.bin` file through the system file picker, adjust offsets if needed, flash.
There is also a full chip erase button.

**One-tap** — drop `firmware.json` and the binaries into
`app/src/main/assets/`, rebuild, and the app boots straight into a single Flash
button with your firmware name on screen. This is what you hand to a customer.

```json
{
  "name": "My Product",
  "version": "1.2.3",
  "parts": [
    { "file": "bootloader.bin", "offset": "0x0" },
    { "file": "partitions.bin", "offset": "0x8000" },
    { "file": "firmware.bin",   "offset": "0x10000" }
  ]
}
```

Assets listed in `parts` are read from the APK, so the phone needs no files and
no storage permission.

## Building

```bash
./scripts/bundle-esptool.sh     # fetches esptool-js from npm, bundles it into assets
./gradlew assembleRelease       # APK in app/build/outputs/apk/release/
```

A fork shipping its own firmware usually wants its own identity too:

```bash
./gradlew assembleRelease -PappId=com.acme.flasher -PappLabel="Acme Flasher" \
                          -PversionName=1.2.3 -PversionCode=10203
```

The esptool-js bundle is a build artifact of a third-party package, so it is not
committed. On Windows, run the same thing by hand:

```
npm install esptool-js
npx esbuild node_modules/esptool-js/lib/index.js --bundle --format=iife ^
    --global-name=esptool --platform=browser --target=es2020 ^
    --outfile=app/src/main/assets/esptool.bundle.js
```

Release builds are unsigned unless you create `keystore.properties` in the repo
root (it is gitignored):

```properties
storeFile=my-release.keystore
storePassword=...
keyAlias=...
keyPassword=...
```

## Using it

1. Connect the board to the phone with a USB OTG cable or adapter.
2. Hold **BOOT**, tap **RESET**, release **BOOT** — this puts the chip into
   download mode.
3. Grant the USB permission when Android asks.
4. Pick your binaries and tap **Flash**.

Step 2 matters more than the docs suggest. On a board with an empty flash the
automatic DTR/RTS reset does not work at all — desktop esptool reports
`Wrong boot mode detected (0x27)` there too, including with `--before usb-reset`.
The app therefore tries `no_reset` first, assuming you did the button dance, and
falls back to an automatic reset (with a USB reopen, because the reset
re-enumerates the device) for boards on a UART bridge where that path is fine.

## Hardware

Anything usb-serial-for-android can drive: Espressif USB-Serial/JTAG (ESP32-S3,
S2, C3, C6, H2 in ROM download mode), CP210x, CH340/CH9102, FTDI, PL2303.
Chip detection, stub loading and flashing are all esptool-js, so chip support
follows whatever that library supports.

Tested on ESP32-S3 (USB-Serial/JTAG, `0x303a:0x1001`) with a Samsung phone on
Android 16: 3.6 MB in about 24 seconds.

## Notes on esptool-js

Version 0.6.0 has two gaps this app works around in `writeFlashRaw()`:
`compress: false` is not implemented (`Yet to handle Non Compressed writes`),
and there is no per-block retry, so a single transient block failure kills the
whole run. Both are fixed upstream in
[PR #244](https://github.com/espressif/esptool-js/pull/244) and
[PR #245](https://github.com/espressif/esptool-js/pull/245); once those land the
workaround can be dropped.

Transient block failures are normal on a phone USB path — the retry catches them
on the first attempt and they only show up in logcat (tag `FlashLog`), not on
screen.

## License

MIT — see [LICENSE](LICENSE). Bundled third-party components are listed in
[NOTICE](NOTICE).
