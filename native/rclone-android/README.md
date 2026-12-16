# Compilación nativa de `librclone.aar` para KiwaSync

## Limitación del entorno de desarrollo en la nube
El contenedor actual de compilación Android incluye JDK 21 y Android SDK (`platforms` y `build-tools`), pero **no dispone de compilador Go, `gomobile`, `clang` ni Android NDK**.

Por este motivo:
1. En la **Etapa 1**, KiwaSync compila su arquitectura Kotlin/Compose, bóveda de seguridad (`AndroidKeyStore`) e interfaz `RcloneEngine` sin simular datos ni falsificar respuestas de rclone.
2. El artefacto nativo oficial (`app/libs/librclone.aar`) se genera de forma reproducible mediante **GitLab CI/CD** (`.gitlab-ci.yml`) o en una estación local Linux/macOS usando `./native/rclone-android/build-librclone.sh`.

## Requisitos para compilar el motor nativo
* Go compatible con la versión fijada en `rclone/go.mod` (p. ej. Go 1.24+).
* Android NDK **r28 o superior** (requerido por la alineación ELF de 16 KB en Android 15+).
* `gomobile` y `gobind` (`golang.org/x/mobile/cmd/...`).
* `CGO_ENABLED=1` obligatorio para que Go use `getaddrinfo` de Bionic en Android y no falle la resolución DNS al faltar `/etc/resolv.conf`.

## Ejecución local
```bash
export ANDROID_SDK_ROOT=/ruta/a/android-sdk
export ANDROID_NDK_HOME=$ANDROID_SDK_ROOT/ndk/28.0.13004108
chmod +x native/rclone-android/build-librclone.sh
./native/rclone-android/build-librclone.sh
```

El script genera `app/libs/librclone.aar` (priorizando `android/arm64`) junto con su suma de verificación `app/libs/librclone.aar.sha256`.
