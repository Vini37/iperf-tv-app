# iPerf3 TV

Приложение для Android TV, которое запускает **iperf3** прямо на приставке/телевизоре
и показывает результат теста скорости сети. Интерфейс полностью на Kotlin + Jetpack Compose,
управляется пультом, колесом мыши и курсором.

## Возможности

- Два режима: **Simple** (адрес сервера + Send/Receive) и **Advanced** (произвольные параметры iperf3).
- Тест скорости в обе стороны: `Send` (upload) и `Receive` (download, флаг `-R`).
- Режим сервера: в Advanced Mode достаточно ввести `-s`.
- Кнопка **START / STOP** — можно прервать как тест, так и запущенный сервер.


## Как это работает

1. `Dockerfile` в несколько стадий:
   - **iperf-builder** — кросс-компилирует iperf3 из исходников под Android ABI
     с помощью Android NDK (arm64-v8a, armeabi-v7a, x86_64, x86);
   - **apk-builder** — ставит Android SDK, собирает Release APK (Gradle 8.2, AGP, Compose),
     подписывает его вашим keystore;
   - **stage-2** — отдаёт готовый `iperf-tv.apk`.
2. При первом запуске приложение распаковывает нужный под ABI бинарник iperf3
   из `assets` в `filesDir`, выдаёт права на запуск и вызывает его через `ProcessBuilder`.

## Требования для сборки

- Только **Docker**. Ни Java, ни Android SDK, ни NDK на хосте не нужны.

## Сборка

```bash
git clone https://github.com/Vini37/iperf-tv-app.git
cd iperf-tv-app

# Положите свои ключи подписи (в репозиторий они не входят — см. раздел «Подпись APK»):
#   app/keystore.jks        — ваш keystore
#   keystore.properties     — параметры подписи

docker build -t iperf-tv-builder .

# Достаём APK из образа:
docker create --name iperf-extract iperf-tv-builder
docker cp iperf-extract:/dist/iperf-tv.apk .
docker rm iperf-extract
```

## Подпись APK

Release-сборка подписывается вашим собственным ключом. В репозитории ключей **нет**
(они в `.gitignore`), поэтому перед сборкой их нужно положить на место.

### Что нужно

| Файл | Где лежит | Назначение |
|---|---|---|
| `keystore.jks` | `app/keystore.jks` | Хранилище ключей (приватный ключ + сертификат) |
| `keystore.properties` | корень проекта (`keystore.properties`) | Пароли и алиас, которые Gradle читает при сборке |

### 1. Генерация keystore

Если `keytool` на хосте не установлен, генерируем ключ в контейнере:

```bash
cd ~/docker/iperf-tv-app

docker run --rm -it -v "$PWD":/w -w /w eclipse-temurin:17-jdk-jammy \
  keytool -genkeypair -v \
    -keystore keystore.jks \
    -keyalg RSA -keysize 2048 \
    -validity 10000 \
    -alias iperf-key \
    -storepass <ПАРОЛЬ_ХРАНИЛИЩА> \
    -keypass  <ПАРОЛЬ_КЛЮЧА> \
    -dname "CN=Common Name, OU=Organizational Unit, O=Organization, L=Locality, S=State/Province, C=Country"

mv keystore.jks app/keystore.jks
```

Параметры:

| Параметр | Что означает |
|---|---|
| `-keystore keystore.jks` | имя файла хранилища (создастся в текущем каталоге) |
| `-keyalg RSA -keysize 2048` | алгоритм и длина ключа (стандарт для Android) |
| `-validity 10000` | срок действия в днях (~27 лет; Google Play требует, чтобы ключ жил дольше приложения) |
| `-alias iperf-key` | имя (алиас) ключа внутри хранилища — придумайте своё, латиницей |
| `-storepass ...` | пароль всего хранилища (минимум 6 символов) |
| `-keypass ...` | пароль самого ключа |
| `-dname "CN=Common Name, OU=Organizational Unit, O=Organization, L=Locality, S=State/Province, C=Country"` | данные владельца сертификата: `CN` — имя, `C` — страна (ISO-код из 2 букв), `O` — организация, `OU` — подразделение, `L` — город, `ST` — регион. Обязательны только `CN` и `C`, остальные можно опустить |

⚠️ **Важно про `-keypass`.** Современные версии `keytool` создают хранилище в формате **PKCS12**,
который не поддерживает разные пароли для хранилища и ключа. При генерации вы увидите
предупреждение:

```
Warning: Different store and key passwords not supported for PKCS12 KeyStores.
Ignoring user-specified -keypass value.
```

Это нормально. Значит, `keyPassword` будет равен `storePassword` — так и укажите в
`keystore.properties`. Если хотите реально разные пароли, нужно явно задать старый формат:
`-storetype JKS` (но он устарел, лучше оставить PKCS12 и одинаковые пароли).

### 2. Файл `keystore.properties`

Создайте в **корне** проекта:

```properties
storeFile=keystore.jks
storePassword=<ПАРОЛЬ_ХРАНИЛИЩА>
keyAlias=iperf-key
keyPassword=<ПАРОЛЬ_КЛЮЧА>
```

Пояснения:

| Ключ | Что означает |
|---|---|
| `storeFile` | путь к файлу хранилища. Указывается **относительно каталога `app/`** (модуля), поэтому просто `keystore.jks` = `app/keystore.jks` |
| `storePassword` | пароль хранилища (тот же, что в `-storepass`) |
| `keyAlias` | алиас ключа внутри хранилища (тот же, что в `-alias`) |
| `keyPassword` | пароль ключа (тот же, что в `-keypass`; для PKCS12 равен `storePassword`) |

Пароли пишутся **как есть**, без кавычек. Если в пароле есть `#`, `!`, `\` — экранируйте
или используйте более простой пароль (латиница + цифры).

### 3. Проверка

Посмотреть, что лежит в хранилище:

```bash
docker run --rm -v "$PWD":/w -w /w eclipse-temurin:17-jdk-jammy \
  keytool -list -v -keystore app/keystore.jks -storepass <ПАРОЛЬ_ХРАНИЛИЩА>
```

Должен показать алиас `iperf-key`, алгоритм RSA 2048 и срок действия.

Проверить подпись готового APK:

```bash
docker run --rm -v "$PWD":/w -w /w eclipse-temurin:17-jdk-jammy \
  jarsigner -verify -verbose -certs iperf-tv.apk | head -n 20
```

В выводе должно быть `jar verified.`


## Установка на ТВ

```bash
adb connect <ip-телевизора>:5555
adb install -r iperf-tv.apk
```

Либо скопировать APK на флешку/в файловый менеджер ТВ и установить вручную.

## Использование

- **Simple Mode** — введите IP сервера, выберите Send или Receive, нажмите START.
- **Advanced Mode** — введите параметры iperf3 без имени бинарника, например:
  - `-c 192.168.1.100 -t 10 -P 4` — тест с 4 потоками;
  - `-c 192.168.1.100 -u -b 100M` — UDP на 100 Мбит/с;
  - `-s` — запустить iperf3-сервер на самом ТВ (для тестов с другого устройства).

## Структура проекта

```
├── Dockerfile                 # многостадийная сборка: iperf3 + APK
├── build_iperf.sh             # кросс-компиляция iperf3 под Android ABI
├── .dockerignore
├── .gitignore                 # исключает ключи и артефакты сборки
├── README.md
├── gradlew, gradle/           # Gradle wrapper 8.2
├── settings.gradle
├── build.gradle
├── gradle.properties
├── keystore.properties        # ЛОКАЛЬНО, не в репозитории (.gitignore)
└── app/
    ├── build.gradle           # applicationId, signingConfig
    ├── keystore.jks           # ЛОКАЛЬНО, не в репозитории (.gitignore)
    └── src/main/
        ├── AndroidManifest.xml
        ├── assets/            # создаётся при сборке в Docker (iperf3 под ABI)
        ├── java/ru/vini37/iperftv/
        │   ├── MainActivity.kt    # UI на Compose, логика экрана
        │   └── IperfRunner.kt     # запуск бинарника, PID, остановка
        └── res/
            ├── mipmap-*/ic_launcher.png   # иконки (48/72/96/144/192 px)
            ├── mipmap-*/banner.png        # баннер Android TV (320×180 dp)
            └── values/
                ├── strings.xml
                └── themes.xml
```

Файлы `keystore.jks` и `keystore.properties` в репозиторий **не входят** — их нужно
создать локально перед сборкой (см. раздел «Подпись APK»).

## Лицензия

Код приложения — MIT.
Сам iperf3 распространяется под BSD 3-Clause (es.net).
