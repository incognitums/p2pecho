<#
.SYNOPSIS
    Local Windows security verification script for p2pecho.
.DESCRIPTION
    Checks Android Manifest/Gradle/Kotlin static security invariants, git-tracked secrets,
    ELF binary hardening + string leaks on libp2pecho.so (or inside -ApkPath), and optionally
    runs Clippy + adversarial fuzz tests.
#>
param(
    [string]$ApkPath = "",
    [string]$AabPath = "",
    [switch]$SkipCargo
)

$ErrorActionPreference = "Stop"
$RepoRoot = Split-Path -Parent $PSScriptRoot
Push-Location $RepoRoot
$exitCode = 0

try {
    Write-Host "=== p2pecho Security Verification ===" -ForegroundColor Cyan

    # 1. Android static security & git-tracked secrets audit
    $pyAudit = @'
import os, pathlib, re, subprocess, sys

files = subprocess.check_output(["git", "ls-files"], text=True).splitlines()
bad_ext = (".jks", ".keystore", ".p12", ".pem", ".key", ".p2pecho-backup", ".p2ptalk-backup")
bad_names = {"keystore.properties", "local.properties", "identity.enc"}
priv_re = re.compile(rb"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")

failed = False
for f in files:
    low = f.lower()
    name = pathlib.Path(f).name.lower()
    if low.endswith(bad_ext) or name in bad_names:
        print(f"[FAIL] Forbidden sensitive file tracked: {f}")
        failed = True
    elif pathlib.Path(f).is_file() and priv_re.search(pathlib.Path(f).read_bytes()):
        print(f"[FAIL] Private key PEM block in tracked file: {f}")
        failed = True
if not failed:
    print(f"[PASS] Tracked files secret check ({len(files)} files)")

manifest = pathlib.Path("android/app/src/main/AndroidManifest.xml").read_text(encoding="utf-8")
play_manifest = pathlib.Path("android/app/src/play/AndroidManifest.xml").read_text(encoding="utf-8")
play_updater = pathlib.Path("android/app/src/play/java/com/incognitums/p2pecho/AppUpdater.kt").read_text(encoding="utf-8")
play_flavor = pathlib.Path("android/app/src/play/java/com/incognitums/p2pecho/FlavorPlatform.kt").read_text(encoding="utf-8")
gradle = pathlib.Path("android/app/build.gradle.kts").read_text(encoding="utf-8")
updater = pathlib.Path("android/app/src/foss/java/com/incognitums/p2pecho/AppUpdater.kt").read_text(encoding="utf-8")

comp_re = re.compile(r"<(?:activity|service|receiver|provider)\b[^>]*>", re.S)
exported_comps = []
for blk in comp_re.findall(manifest):
    if 'android:exported="true"' in blk:
        m = re.search(r'android:name="([^"]+)"', blk)
        exported_comps.append(m.group(1) if m else "<unknown>")

checks = [
    ("Manifest allowBackup=false", 'android:allowBackup="false"' in manifest),
    ("Manifest usesCleartextTraffic=false", 'android:usesCleartextTraffic="false"' in manifest),
    ("Manifest not debuggable", 'android:debuggable="true"' not in manifest),
    ("Base manifest excludes REQUEST_INSTALL_PACKAGES", "REQUEST_INSTALL_PACKAGES" not in manifest),
    ("Base manifest excludes REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in manifest),
    ("Base manifest excludes FOREGROUND_SERVICE_DATA_SYNC", "FOREGROUND_SERVICE_DATA_SYNC" not in manifest),
    ("Play manifest removes REQUEST_INSTALL_PACKAGES", "REQUEST_INSTALL_PACKAGES" in play_manifest and 'tools:node="remove"' in play_manifest),
    ("Play manifest removes REQUEST_IGNORE_BATTERY_OPTIMIZATIONS", "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" in play_manifest),
    ("Play manifest removes FOREGROUND_SERVICE_DATA_SYNC", "FOREGROUND_SERVICE_DATA_SYNC" in play_manifest),
    ("Play AppUpdater has no GitHub URL", "api.github.com" not in play_updater and "github.com/" not in play_updater),
    ("Play AppUpdater has no HttpURLConnection", "HttpURLConnection" not in play_updater),
    ("Play AppUpdater has no package-archive MIME", "vnd.android.package-archive" not in play_updater),
    ("Play FlavorPlatform has no direct battery intent", "ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" not in play_flavor),
    ("Gradle targetSdk = 36", "targetSdk = 36" in gradle),
    ("Gradle useLegacyPackaging = false", "useLegacyPackaging = false" in gradle),
    (f"Manifest exported restricted ({exported_comps})", set(exported_comps) == {".MainActivity", ".BootReceiver"}),
    ("Gradle dependenciesInfo includeInApk=false", "includeInApk = false" in gradle),
    ("Gradle dependenciesInfo includeInBundle=false", "includeInBundle = false" in gradle),
    ("Gradle release no debug signing fallback", 'signingConfigs.getByName("debug")' not in gradle),
    ("AppUpdater opt-in auto-check default false", "getBoolean(KEY_AUTO_CHECK_ENABLED, false)" in updater),
    ("AppUpdater instanceFollowRedirects=false", "instanceFollowRedirects = false" in updater),
    ("AppUpdater URL(trimmed) parser parity", "URL(trimmed)" in updater),
    ("AppUpdater SHA-256 verification", "SHA-256" in updater),
    ("AppUpdater pinned official cert", "4e403797f416466de8f893170f9fc0cf030ca8e093b888b8880ab3a93b65a0ae" in updater),
    ("AppUpdater GET_SIGNING_CERTIFICATES", "GET_SIGNING_CERTIFICATES" in updater),
]

banned_kt = ("WebView", "MODE_WORLD_READABLE", "MODE_WORLD_WRITEABLE", "TrustAll", "HostnameVerifier")
kt_root = pathlib.Path("android/app/src")
kt_hits = []
for kt in sorted(kt_root.rglob("*.kt")):
    txt = kt.read_text(encoding="utf-8")
    for pat in banned_kt:
        if pat in txt:
            kt_hits.append(f"{kt}: {pat}")
checks.append((f"Kotlin zero banned anti-patterns (hits={kt_hits})", len(kt_hits) == 0))

for label, ok in checks:
    print(f"[{'PASS' if ok else 'FAIL'}] {label}")
    if not ok:
        failed = True

if failed:
    sys.exit(1)
'@
    $pyAudit | python -
    if ($LASTEXITCODE -ne 0) { $exitCode = 1 }

    # 2. ELF Hardening & Binary String Scan
    $androidHome = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "C:\Users\csuti\AppData\Local\Android\Sdk" }
    $readobj = Join-Path $androidHome "ndk\26.1.10909125\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readobj.exe"
    $defaultSo = Join-Path $RepoRoot "android\app\src\main\jniLibs\arm64-v8a\libp2pecho.so"
    $env:P2PECHO_AUDIT_APK = $ApkPath
    $env:P2PECHO_AUDIT_AAB = $AabPath
    $env:P2PECHO_AUDIT_SO = $defaultSo
    $env:P2PECHO_AUDIT_READOBJ = $readobj

    $pyElf = @'
import os, pathlib, re, subprocess, sys, tempfile, zipfile

apk_path = os.environ.get("P2PECHO_AUDIT_APK", "").strip()
aab_path = os.environ.get("P2PECHO_AUDIT_AAB", "").strip()
default_so = os.environ.get("P2PECHO_AUDIT_SO", "")
readobj = os.environ.get("P2PECHO_AUDIT_READOBJ", "")

if not pathlib.Path(readobj).is_file():
    print(f"[FAIL] llvm-readobj not found at {readobj}")
    sys.exit(1)

targets = []
if apk_path:
    with zipfile.ZipFile(apk_path, "r") as zf:
        for name in sorted(zf.namelist()):
            if name.startswith("lib/arm64-v8a/") and name.endswith(".so"):
                targets.append((f"{apk_path}!{name}", name.endswith("libp2pecho.so"), zf.read(name)))
if aab_path:
    with zipfile.ZipFile(aab_path, "r") as zf:
        for name in sorted(zf.namelist()):
            if name.startswith("base/lib/arm64-v8a/") and name.endswith(".so"):
                targets.append((f"{aab_path}!{name}", name.endswith("libp2pecho.so"), zf.read(name)))
if not targets:
    if not pathlib.Path(default_so).is_file():
        print(f"[WARN] Prebuilt .so not found at {default_so}; skipping ELF audit")
        sys.exit(0)
    targets.append((default_so, True, pathlib.Path(default_so).read_bytes()))

failed = False
for source_label, is_main_so, so_bytes in targets:
    fd, tmp_so = tempfile.mkstemp(suffix=".so")
    os.close(fd)
    try:
        pathlib.Path(tmp_so).write_bytes(so_bytes)
        print(f"Inspecting ELF: {source_label} ({len(so_bytes)} bytes)")
        ro = subprocess.check_output(
            [readobj, "--file-headers", "--program-headers", "--dynamic-table", tmp_so],
            text=True,
            encoding="utf-8",
            errors="ignore",
        )
        loads = re.findall(r"ProgramHeader\s*\{[^}]*?Type:\s*PT_LOAD[^}]*?\}", ro, re.S)
        align_ok = bool(loads) and all(
            (m := re.search(r"Alignment:\s*(\d+)", blk)) and int(m.group(1)) >= 16384
            for blk in loads
        )
        print(f"[{'PASS' if align_ok else 'FAIL'}] ELF PT_LOAD Alignment >= 16384 ({len(loads)} segments)")
        if not align_ok:
            failed = True

        if is_main_so:
            m_stack = re.search(r"Type: PT_GNU_STACK.*?\}", ro, re.S)
            stack_ok = bool(m_stack and "PF_R" in m_stack.group(0) and "PF_W" in m_stack.group(0) and "PF_X" not in m_stack.group(0))
            elf_checks = [
                ("ELF SharedObject (PIE)", "Type: SharedObject" in ro),
                ("ELF PT_GNU_RELRO", "PT_GNU_RELRO" in ro),
                ("ELF BIND_NOW (Full RELRO)", "BIND_NOW" in ro),
                ("ELF NX Stack (PT_GNU_STACK RW, no X)", stack_ok),
            ]
            for label, ok in elf_checks:
                print(f"[{'PASS' if ok else 'FAIL'}] {label}")
                if not ok:
                    failed = True

            for pat in (b"BEGIN PRIVATE KEY", b"BEGIN RSA PRIVATE KEY", b"BEGIN EC PRIVATE KEY", b"ANDROID_KEYSTORE", b"p2pecho-release.jks"):
                cnt = so_bytes.count(pat)
                ok = (cnt == 0)
                print(f"[{'PASS' if ok else 'FAIL'}] Binary secret pattern {pat!r} count={cnt}")
                if not ok:
                    failed = True

            for host_pat in (b"C:\\Users\\", b"/home/runner"):
                cnt = so_bytes.count(host_pat)
                if cnt > 0:
                    print(f"[WARN] Host path leak {host_pat!r} count={cnt} (expected 0 only after --remap-path-prefix build)")
                else:
                    print(f"[PASS] Host path pattern {host_pat!r} count=0")
    finally:
        if os.path.exists(tmp_so):
            os.remove(tmp_so)

if failed:
    sys.exit(1)
'@
    $pyElf | python -
    if ($LASTEXITCODE -ne 0) { $exitCode = 1 }

    # 3. Rust Clippy & Fuzz Tests
    if (-not $SkipCargo) {
        Write-Host "`nRunning cargo clippy..." -ForegroundColor Cyan
        & cargo clippy --all-targets -- -D clippy::correctness -D clippy::suspicious
        if ($LASTEXITCODE -ne 0) { $exitCode = 1 }

        Write-Host "`nRunning security_fuzz_test..." -ForegroundColor Cyan
        & cargo test --test security_fuzz_test
        if ($LASTEXITCODE -ne 0) { $exitCode = 1 }
    } else {
        Write-Host "`n[SKIP] Cargo Clippy & fuzz tests skipped (-SkipCargo)" -ForegroundColor Yellow
    }
}
finally {
    Pop-Location
}

if ($exitCode -ne 0) {
    Write-Host "`nSecurity verification FAILED." -ForegroundColor Red
} else {
    Write-Host "`nSecurity verification PASSED." -ForegroundColor Green
}
exit $exitCode
