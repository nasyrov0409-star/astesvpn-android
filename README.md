# AstesVPN для Android

Клиент AstesVPN — форк [v2rayNG](https://github.com/2dust/v2rayNG) на ядре Xray.
Распространяется на условиях **GNU General Public License v3.0**, как и оригинальный проект.

Исходный код опубликован во исполнение требований GPL-3.0: любой, кто получил собранное
приложение, имеет право получить и его исходный код.

## Что изменено относительно v2rayNG

- **`StoreActivity`** — новый экран запуска: личный кабинет открывается как веб-интерфейс,
  а нативный VPN-движок управляется из него через JS-мост `window.AndroidVpn`
  (`listServers`, `selectAndConnect`, `disconnect`, `isRunning`, `pingAll`, `bringToFront`,
  `startBootstrapVpn` / `stopBootstrapVpn`).
- **Состояние туннеля между процессами** — ядро работает в отдельном процессе, поэтому
  состояние берётся из broadcast-сообщений сервиса и проверки живого сервиса, а не из
  переменной в памяти.
- **Замер задержки до серверов** — TCP-connect до каждого узла подписки.
- **Временный туннель для входа** — поднимается на время авторизации и выключается после неё.
- **Брендинг** — название, иконка, `applicationId`.
- **Варианты сборки** — `playstore` (прямая раздача) и `gplay` (для Google Play,
  без витрины покупок и без разрешений `CAMERA` / `QUERY_ALL_PACKAGES`).

## Сборка

Требуется JDK 17 и Android SDK (compileSdk 37).

```bash
cd V2rayNG
./gradlew assemblePlaystoreRelease   # прямая раздача
./gradlew bundleGplayRelease         # Google Play (AAB)
```

### Нативные библиотеки

Бинарные зависимости в репозиторий не входят — их нужно положить в `V2rayNG/app/libs/`:

- `libv2ray.aar` — из релизов [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)
- `libhev-socks5-tunnel.so` и `libhevsockstun.so` для каждой ABI
  (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) — из официального релизного APK v2rayNG

### Подпись релиза

Ключ подписи в репозиторий не входит. Скопируйте `V2rayNG/keystore.properties.example`
в `V2rayNG/keystore.properties` и укажите свои значения. Без этого файла проект собирается,
но подписанный релиз получить нельзя.

## Лицензии используемых компонентов

| Компонент | Лицензия |
|---|---|
| [v2rayNG](https://github.com/2dust/v2rayNG) | GPL-3.0 |
| [Xray-core](https://github.com/XTLS/Xray-core) | MPL-2.0 |
| [AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite) | MPL-2.0 |
| [hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) | Apache-2.0 |
| GeoIP / GeoSite (v2fly) | CC-BY-SA-4.0 |

## Отказ от гарантий

Программа распространяется в надежде, что она будет полезной, но **БЕЗ КАКИХ-ЛИБО ГАРАНТИЙ**,
в том числе без подразумеваемых гарантий товарного состояния или пригодности для определённой
цели. Подробности — в файле [LICENSE](LICENSE) и в тексте
[GNU GPL v3.0](https://www.gnu.org/licenses/gpl-3.0.html).
