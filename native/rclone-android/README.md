# Compilación nativa de `librclone.aar` para KiwaSync

## Fuente única de verdad
La versión y los parámetros del motor se centralizan en `native/rclone-android/rclone-version.properties` (actualmente **`v1.76.1`**). El archivo usa pares `CLAVE=VALOR` compatibles con el lector shell de CI; Gradle y ambos workflows leen esta misma fuente.

## Parche mínimo documentado (`patches/kiwasync_env.go`)
El paquete oficial `github.com/rclone/rclone/librclone/gomobile` no expone métodos para configurar variables de entorno del proceso Go antes de llamar a `RcloneInitialize()`.
Durante la compilación, `build-librclone.sh` copia `patches/kiwasync_env.go` dentro de `librclone/gomobile/` añadiendo únicamente wrappers sobre `os.Setenv` / `os.Unsetenv` / `os.Getenv` con una lista blanca estricta (`RCLONE_CONFIG`, `RCLONE_CONFIG_PASS`, `RCLONE_ASK_PASSWORD`, `TMPDIR`, `HOME`, `XDG_CONFIG_HOME`, `XDG_CACHE_HOME`, `GOMEMLIMIT`, etc.). No se mantiene una bifurcación completa de rclone.

## Compatibilidad DLNA con Android 11+

La ruta DLNA/SSDP recibe desde Android (ConnectivityManager + NetworkInterface) el nombre, índice, MTU, IPv4 y prefijo de la interfaz Wi-Fi activa. El parche de rclone construye `net.Interface` con ese snapshot y entrega a SSDP una función `InterfaceAddrs` basada en la IPv4 obtenida por Android, sin recurrir a las consultas Netlink bloqueadas.

El build fija `anacrolix/dms@ed8d06b42166c34d490d1171cead1989db2abc2e`, que añade `ssdp.Server.InterfaceAddrs`. Antes de gomobile se aplica y prueba el parche de rclone. Si faltan datos del snapshot, DLNA falla explícitamente en lugar de escuchar en todas las interfaces.

## Requisitos de compilación
* `go` compatible con la directiva `go X.Y` del `go.mod` de la release oficial de rclone (el script valida automáticamente esta condición y falla si Go es anterior).
* Android NDK **28 o superior** (verificado por el script).
* `CGO_ENABLED=1` (obligatorio en Android para usar el resolver DNS de Bionic).
* Alineación ELF de **16 KB** (`-Wl,-z,max-page-size=16384`, verificada con `readelf -lW`).
* Verificación de firmas Java (`javap`) contra `LibrcloneEngine.kt`.

## Automatización en GitHub Actions
* `.github/workflows/android-build.yml`: Compila `librclone.aar`, ejecuta pruebas unitarias y de Robolectric, compila el APK debug (y release si existen los secrets de firma), verifica que `libgojni.so` está incluido en el APK y publica artefactos/releases.
* `.github/workflows/rclone-auto-update.yml`: Consulta semanalmente las releases estables de `rclone/rclone` y abre un Pull Request controlado actualizando `rclone-version.properties` si aparece una versión posterior.

## Limitación del entorno local/sandbox de generación
El entorno de ejecución actual carece de `go`, `gomobile`, Android NDK y credenciales de push a GitHub. El código fuente Android, el script nativo y los workflows de GitHub Actions están listos para ejecutarse en el runner de GitHub o en cualquier máquina Linux/macOS con Go + NDK 28+.
