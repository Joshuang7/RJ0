@echo off
REM Build a minimal WebView APK without Gradle.
REM Requires: JDK (javac/keytool), Android SDK (build-tools, platforms/android-34)
setlocal enabledelayedexpansion

set SDK=G:\Android\Sdk
set BT=%SDK%\build-tools\34.0.0
set PLATFORM=%SDK%\platforms\android-34\android.jar
set PROJ=%~dp0
set OUT=%PROJ%build
set PKG=com.ths.reader

if not exist "%OUT%" mkdir "%OUT%"
if not exist "%OUT%\classes" mkdir "%OUT%\classes"
if exist "%OUT%\classes\*" del /q "%OUT%\classes\*" >nul 2>&1

echo [1/7] aapt2 compile
"%BT%\aapt2.exe" compile --dir "%PROJ%res" -o "%OUT%\res.zip" || goto :err

echo [2/7] aapt2 link
"%BT%\aapt2.exe" link -o "%OUT%\base.apk" -I "%PLATFORM%" --manifest "%PROJ%AndroidManifest.xml" -R "%OUT%\res.zip" --java "%OUT%\gen" || goto :err

echo [3/7] javac
javac -source 17 -target 17 -encoding UTF-8 -classpath "%PLATFORM%" -d "%OUT%\classes" "%PROJ%src\com\ths\reader\MainActivity.java" || goto :err

echo [4/7] d8
"%BT%\d8.bat" --lib "%PLATFORM%" --min-api 24 --output "%OUT%" "%OUT%\classes\com\ths\reader\MainActivity.class" || goto :err

echo [5/7] add classes.dex
python -c "import zipfile,sys; z=zipfile.ZipFile(r'%OUT%\base.apk','a'); z.write(r'%OUT%\classes.dex','classes.dex'); z.close()" || goto :err

echo [6/7] zipalign
"%BT%\zipalign.exe" -f 4 "%OUT%\base.apk" "%OUT%\aligned.apk" || goto :err

echo [7/7] sign
if not exist "%PROJ%debug.keystore" (
  keytool -genkeypair -keystore "%PROJ%debug.keystore" -storepass android -keypass android -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" || goto :err
)
"%BT%\apksigner.bat" sign --ks "%PROJ%debug.keystore" --ks-pass pass:android --key-pass pass:android --out "%PROJ%ths-reader.apk" "%OUT%\aligned.apk" || goto :err

echo.
echo OK: %PROJ%ths-reader.apk
goto :eof

:err
echo BUILD FAILED at step above
exit /b 1
