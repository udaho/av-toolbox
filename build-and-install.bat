@echo off
setlocal EnableExtensions DisableDelayedExpansion

if "%~1"=="/?" goto usage
if "%~1"=="--help" goto usage
if not "%~2"=="" (
    echo Usage: %~nx0 [adb-serial ^| --build-only] 1>&2
    exit /b 2
)

pushd "%~dp0" || exit /b 1
set "AVT_SDK="
call :find_sdk "%ANDROID_HOME%"
if not defined AVT_SDK call :find_sdk "%ANDROID_SDK_ROOT%"
if not defined AVT_SDK call :find_sdk "%LOCALAPPDATA%\Android\Sdk"
if not defined AVT_SDK (
    echo Android SDK 36 with Build Tools 36.0.0 was not found. 1>&2
    echo Set ANDROID_HOME to your Android SDK directory and try again. 1>&2
    goto failed
)
set "ANDROID_HOME=%AVT_SDK%"
set "ANDROID_SDK_ROOT=%AVT_SDK%"
set "AVT_ADB=%AVT_SDK%\platform-tools\adb.exe"

if /i "%~1"=="--build-only" goto build_only
if not exist "%AVT_ADB%" goto adb_unavailable

rem Select one USB device by default, even if an emulator is running.
set "AVT_TARGET=-d"
if not "%~1"=="" set "AVT_TARGET=-s "%~1""
"%AVT_ADB%" %AVT_TARGET% get-state >nul 2>nul
if errorlevel 1 goto device_unavailable

set "AVT_ABI="
for /f "delims=" %%A in ('""%AVT_ADB%" %AVT_TARGET% shell getprop ro.product.cpu.abi"') do set "AVT_ABI=%%A"
if /i "%AVT_ABI%"=="arm64-v8a" goto build_for_device
if /i "%AVT_ABI%"=="x86_64" goto build_for_device
echo AVToolbox supports arm64-v8a and x86_64 Android devices. 1>&2
if "%~1"=="" goto build_only
goto failed

:adb_unavailable
if "%~1"=="" (
    echo Android Platform-Tools unavailable. Installation skipped.
    goto build_only
)
echo Android Platform-Tools is required to install on a selected device. 1>&2
goto failed

:device_unavailable
if "%~1"=="" (
    echo No single authorized USB device is ready. Installation skipped.
    goto build_only
)
echo The requested ADB device is unavailable. Connect and authorize it, or use --build-only. 1>&2
"%AVT_ADB%" devices -l
goto failed

:build_only
set "AVT_TARGET="
set "AVT_ABI_ARG="
set "AVT_APK=%CD%\app\build\outputs\apk\debug\app-debug.apk"
echo Building universal AVToolbox debug APK...
goto build

:build_for_device
set "AVT_ABI_ARG=-PavtoolboxDeviceAbi=%AVT_ABI%"
set "AVT_APK=%CD%\app\build\device\%AVT_ABI%\outputs\apk\debug\app-debug.apk"
echo Building AVToolbox debug APK for %AVT_ABI%...

:build
call "%~dp0gradlew.bat" :app:assembleDebug %AVT_ABI_ARG% --console=plain
if errorlevel 1 (
    echo Build failed. Installation skipped. 1>&2
    goto failed
)
if not exist "%AVT_APK%" (
    echo Build finished without producing the expected APK: "%AVT_APK%" 1>&2
    goto failed
)

echo APK: "%AVT_APK%"
if not defined AVT_TARGET goto succeeded
echo Stream-installing AVToolbox...
"%AVT_ADB%" %AVT_TARGET% install --streaming -r "%AVT_APK%"
if errorlevel 1 goto failed

:succeeded
popd
exit /b 0

:find_sdk
if "%~1"=="" exit /b 0
if not exist "%~1\platforms\android-36\android.jar" exit /b 0
if not exist "%~1\build-tools\36.0.0\aapt2.exe" exit /b 0
set "AVT_SDK=%~f1"
exit /b 0

:failed
popd
exit /b 1

:usage
echo Usage: %~nx0 [adb-serial ^| --build-only]
echo With one authorized USB device, builds and stream-installs the debug APK.
echo Otherwise builds a universal APK and prints its path.
echo Pass an ADB serial to select a specific device, or --build-only to skip installation.
exit /b 0
