#!/usr/bin/env python3
"""Static security and contract checks for the KiwaFish IPC provider."""

from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def read(path: str) -> str:
    return (ROOT / path).read_text(encoding="utf-8")


provider = read("app/src/main/java/com/example/provider/KiwaFishBridgeProvider.kt")
backend = read("app/src/main/java/com/example/provider/KiwaSafBackend.kt")
manifest = read("app/src/main/AndroidManifest.xml")
app_gradle = read("app/build.gradle.kts")
workflow = read(".github/workflows/android-build.yml")

checks = {
    "bridge is a separate exported ContentProvider": (
        'android:name=".provider.KiwaFishBridgeProvider"' in manifest
        and 'android:authorities="com.aistudio.kiwasync.kwrcln.kiwafish"' in manifest
        and 'android:exported="true"' in manifest
        and 'android:grantUriPermissions="false"' in manifest
    ),
    "caller UID must map to exactly the KiwaFish package": (
        "Binder.getCallingUid()" in provider
        and "getPackagesForUid(callerUid)" in provider
        and "packages.size != 1 || packages[0] != KIWA_FISH_PACKAGE" in provider
        and 'private const val KIWA_FISH_PACKAGE = "io.github.leaenojqdo.kiwafish"' in provider
        and "Process.myUid()" not in provider
    ),
    "package visibility is declared in both directions": (
        'android:name="io.github.leaenojqdo.kiwafish"' in manifest
    ),
    "catalog does not export endpoint credentials": (
        "backend.listKiwaFishRemoteServers()" in provider
        and "METHOD_LIST_SERVERS" in provider
        and "METHOD_GET_ENDPOINT" in provider
        and "KEY_OFFSET" in provider
        and "KEY_LIMIT" in provider
        and "MAX_PAGE_SIZE = 250" in provider
        and "putBoolean(KEY_HAS_MORE" in provider
        and "backend.resolveKiwaFishEndpoint(serverId)" in provider
    ),
    "server discovery never resolves or exports credentials": (
        "fun listKiwaFishRemoteServers()" in backend
        and "authorization = null" in backend
        and "resolveEndpoint(" not in backend.split("fun listKiwaFishRemoteServers()", 1)[1].split("fun resolveKiwaFishEndpoint(", 1)[0]
        and ".put(\"authorization\", server.authorization ?: JSONObject.NULL)" in provider
    ),
    "credentials are resolved only for a single active server": (
        "fun resolveKiwaFishEndpoint(serverKey: String)" in backend
        and "resolveRemoteActiveServer(serverKey)" in backend
        and "authorization = null" in backend
        and "authorization = endpoint.authHeaderValue" in backend
        and 'host != "127.0.0.1" && host != "::1"' in backend
    ),
    "stopped configured servers remain distinguishable from deleted servers": (
        "fun listKiwaFishRemoteServers()" in backend
        and "runtimeStates.value" in backend
        and "active = active" in backend
        and 'host in setOf("", "0.0.0.0", "::", "127.0.0.1", "::1")' in backend
        and "El servidor remoto está detenido o no disponible en KiwaSync." in backend
        and "throw IOException" in backend
    ),
    "metadata calls reuse the existing HTTP/WebDAV client": (
        "httpClient.listChildren(resolveEndpoint(active), normalized)" in backend
        and "httpClient.stat(" in backend
        and "SafDocumentId.normalizeAndValidatePath(relativePath)" in backend
    ),
    "the original DocumentsProvider remains intact": (
        'android:name=".provider.KiwaDocumentsProvider"' in manifest
        and 'android:authorities="${applicationId}.documents"' in manifest
    ),
    "provider package and KiwaFish package identifiers match build configuration": (
        'applicationId = "com.aistudio.kiwasync.kwrcln"' in app_gradle
        and 'KIWA_FISH_PACKAGE = "io.github.leaenojqdo.kiwafish"' in provider
    ),
    "optimized variant is release-signed, minified, shrunk and non-debuggable": (
        'create("optimized")' in app_gradle
        and "isDebuggable = false" in app_gradle
        and "isMinifyEnabled = true" in app_gradle
        and "isShrinkResources = true" in app_gradle
        and 'signingConfig = signingConfigs.getByName("release")' in app_gradle
    ),
    "CI builds and publishes exactly one optimized APK": (
        "./gradlew :app:assembleOptimized -PkiwaArm64Only=true --no-daemon" in workflow
        and "assembleRelease" not in workflow
        and "APK_COUNT" in workflow
        and 'name: kiwasync-arm64-signed-optimized-apk' in workflow
        and "app/build/outputs/apk/optimized/*.apk" in workflow
        and "app/build/outputs/apk/release/*.apk" not in workflow
        and "RELEASE_APKS" not in workflow
    ),
    "build remains manual-only": (
        "workflow_dispatch:" in workflow
        and "on:\n  push:" not in workflow
    ),
}

failed = 0
for description, passed in checks.items():
    print(f"[{'PASS' if passed else 'FAIL'}] {description}")
    failed += not passed

print(f"KiwaFish IPC contract checks: {len(checks) - failed}/{len(checks)} passed")
raise SystemExit(1 if failed else 0)
