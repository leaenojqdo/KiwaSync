# KiwaSync

KiwaSync es una aplicación Android para administrar almacenamiento remoto, transferencias y servidores locales de archivos y medios. Integra rclone como motor y añade una interfaz Android nativa.

## Integración privada con KiwaFish

KiwaSync conserva su `DocumentsProvider` para los selectores Android. Además, expone un proveedor IPC independiente para la integración con KiwaFish:

- `listServers` entrega IDs estables, protocolo y estado de los servidores HTTP/WebDAV configurados, sin endpoints ni credenciales.
- `listChildren` y `statEntry` reutilizan el cliente HTTP/WebDAV existente para metadatos.
- `getEndpoint` solo se ejecuta al abrir un medio y entrega el endpoint loopback junto con el encabezado Authorization transitorio.
- Cada llamada valida el UID y exige que el único paquete asociado sea `io.github.leaenojqdo.kiwafish`. La visibilidad del paquete está declarada para Android 11+.
- Los servidores detenidos siguen apareciendo como raíces no disponibles, de modo que Jellyfin pueda distinguir una interrupción temporal de una eliminación.

El proveedor no crea otro motor rclone, no modifica el contrato SAF actual y no persiste credenciales en KiwaFish. Para usar la integración se necesita instalar una compilación de KiwaSync que incluya este proveedor.

## Tecnologías y herramientas

- Kotlin y Jetpack Compose para la aplicación Android.
- Android Gradle Plugin 9.1.1, Kotlin 2.4.21 y Gradle Wrapper.
- Android SDK 36; mínimo Android 11 (API 30).
- Go y gomobile para compilar el motor nativo.
- rclone oficial **v1.76.1**, fijado en `native/rclone-android/rclone-version.properties`.
- Android NDK **28.0.13004108** o posterior; objetivo nativo actual `android/arm64`.
- GitHub Actions para las compilaciones y pruebas automatizadas.

## Compilar y probar

En un entorno con JDK 17+, Android SDK, Go compatible con la versión fijada de rclone y Android NDK 28+:

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

Para regenerar el AAR nativo:

```bash
./native/rclone-android/build-librclone.sh
```

Consulta [native/rclone-android/README.md](native/rclone-android/README.md) para los requisitos y verificaciones de la compilación nativa.

## Licencia

El código original de KiwaSync está publicado bajo **MIT**. Los componentes de terceros conservan sus propias licencias; consulta [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) y los archivos de `LICENSES/`. La licencia MIT de KiwaSync no sustituye ni modifica las licencias de rclone, AndroidX u otras dependencias.
