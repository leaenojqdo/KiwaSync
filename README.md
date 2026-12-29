# KiwaSync

KiwaSync es una aplicación Android para administrar almacenamiento remoto, transferencias y servidores locales de archivos y medios. Integra rclone como motor y añade una interfaz Android nativa.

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
