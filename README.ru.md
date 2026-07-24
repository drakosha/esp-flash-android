# esp-flash-android

Прошивка чипов Espressif с телефона по USB OTG. Без компьютера, без Python:
выбрал файлы, нажал «Прошить».

[English version](README.md)

Приложение — тонкая Kotlin-обвязка вокруг
[esptool-js](https://github.com/espressif/esptool-js) в WebView: протокол
esptool говорит реализация самого Espressif, а Kotlin владеет только USB-портом
через [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android).

## Зачем это нужно

Штатный ответ Espressif для Android — Chrome и `web-serial-polyfill`, то есть
вкладка браузера; в поле, когда отдаёшь плату другому человеку, это неудобно.
На Play Store есть закрытые флэшеры. Чего не было — открытой нативной обвязки,
которую можно форкнуть и собрать со своей прошивкой внутри.

Плюс здесь лежит фикс, который нигде не описан и сам не находится:
**usb-serial-for-android открывает порт с DTR и RTS в нуле, а ESP32-S3 в режиме
USB-Serial/JTAG при опущенном DTR не читает свой OUT-endpoint.** Любая запись
висит до таймаута и падает с `SerialTimeoutException ... rc=-1`, SYNC-пакет не
доходит до чипа, esptool сдаётся с `Failed to connect with the device`.
Десктопный esptool на это не натыкается, потому что pyserial поднимает обе линии
при открытии порта. Весь фикс — две строки в `UsbSerialManager.connect()`, но без
них не работает вообще ничего.

## Два режима

**Обычный** — по умолчанию. Выбираешь пресет раскладки под чип, назначаешь
каждому разделу `.bin` через системный пикер, правишь адреса, прошиваешь. Есть
кнопка полного стирания флеша.

**В один тап** — кладёшь `firmware.json` и бинарники в
`app/src/main/assets/`, пересобираешь, и приложение сразу показывает одну кнопку
«Прошить» с названием твоей прошивки. Такую сборку и отдают заказчику.

```json
{
  "name": "Мой продукт",
  "version": "1.2.3",
  "parts": [
    { "file": "bootloader.bin", "offset": "0x0" },
    { "file": "partitions.bin", "offset": "0x8000" },
    { "file": "firmware.bin",   "offset": "0x10000" }
  ]
}
```

Файлы из `parts` читаются прямо из APK — телефону не нужны ни файлы, ни
разрешение на хранилище.

## Сборка

```bash
./scripts/bundle-esptool.sh     # тянет esptool-js из npm и бандлит в assets
./gradlew assembleRelease       # APK в app/build/outputs/apk/release/
```

Форк со своей прошивкой обычно хочет и своё имя:

```bash
./gradlew assembleRelease -PappId=com.acme.flasher -PappLabel="Acme Flasher" \
                          -PversionName=1.2.3 -PversionCode=10203
```

Бандл esptool-js — сборочный артефакт чужого пакета, поэтому в репозитории его
нет. На Windows то же самое руками:

```
npm install esptool-js
npx esbuild node_modules/esptool-js/lib/index.js --bundle --format=iife ^
    --global-name=esptool --platform=browser --target=es2020 ^
    --outfile=app/src/main/assets/esptool.bundle.js
```

Release собирается неподписанным, пока в корне репозитория нет
`keystore.properties` (он в .gitignore):

```properties
storeFile=my-release.keystore
storePassword=...
keyAlias=...
keyPassword=...
```

## Как пользоваться

1. Подключи плату к телефону кабелем или переходником USB OTG.
2. Зажми **BOOT**, нажми **RESET**, отпусти **BOOT** — чип уйдёт в download mode.
3. Дай разрешение на USB, когда Android спросит.
4. Выбери файлы и нажми **«Прошить»**.

Второй пункт важнее, чем кажется по документации. На плате с пустым флешем
автоматический сброс через DTR/RTS не работает вообще — десктопный esptool там
тоже отвечает `Wrong boot mode detected (0x27)`, в том числе с
`--before usb-reset`. Поэтому приложение сначала пробует `no_reset`, считая что
кнопки ты нажал, и только потом откатывается на автосброс (с переоткрытием USB,
потому что сброс переэнумерирует устройство) — для плат на UART-мосте, где этот
путь штатно работает.

## Железо

Всё, что умеет usb-serial-for-android: Espressif USB-Serial/JTAG (ESP32-S3, S2,
C3, C6, H2 в ROM download mode), CP210x, CH340/CH9102, FTDI, PL2303. Определение
чипа, загрузка стаба и запись — целиком esptool-js, так что список чипов равен
списку этой библиотеки.

Проверено на ESP32-S3 (USB-Serial/JTAG, `0x303a:0x1001`) с телефоном Samsung на
Android 16: 3.6 МБ примерно за 24 секунды.

## Про esptool-js

В версии 0.6.0 две дыры, которые приложение обходит в `writeFlashRaw()`: не
реализован `compress: false` (`Yet to handle Non Compressed writes`) и нет
per-block retry, из-за чего один случайный сбой блока убивает всю прошивку.
Обе закрыты в апстриме — [PR #244](https://github.com/espressif/esptool-js/pull/244)
и [PR #245](https://github.com/espressif/esptool-js/pull/245); когда их вмёржат,
обходной путь можно выкинуть.

Случайные сбои блоков на телефонном USB — норма, retry ловит их с первой
повторной попытки, и на экран они не выводятся: только в logcat, тег `FlashLog`.

## Лицензия

MIT — см. [LICENSE](LICENSE). Сторонние компоненты перечислены в
[NOTICE](NOTICE).
