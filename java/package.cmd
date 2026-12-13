@echo off
rem SPDX-License-Identifier: Apache-2.0
rem Build the desktop app and package it for Windows with jpackage (JDK 21+), for your own machine. NOT RELEASED:
rem it bundles a Java runtime and OpenJFX (GPL-2.0 with the Classpath Exception); releases ship only permissively
rem licensed files (java\dist.sh). See THIRD_PARTY_NOTICES.md.
rem   package.cmd            app image (a folder with the app and its own Java runtime)
rem   package.cmd installer  .msi (needs the WiX Toolset on PATH)
setlocal
cd /d "%~dp0"
rem the Maven version names the app's jar; the installer's version is TPK_VERSION (the release
rem workflow sets it from the tag v1.2.3), else the Maven version
set JAR_VERSION=0.1.0
set VERSION=%TPK_VERSION%
if "%VERSION%"=="" set VERSION=%JAR_VERSION%
set MODULES=java.base,java.desktop,java.logging,java.management,java.naming,java.net.http,java.prefs,java.scripting,java.sql,java.xml,jdk.jsobject,jdk.unsupported,jdk.xml.dom,jdk.zipfs,jdk.crypto.ec,jdk.localedata,jdk.charsets
call mvn -q -B package -DskipTests || exit /b 1
if exist target\jpackage rmdir /s /q target\jpackage
mkdir target\jpackage\input
copy /y app\target\tornado-perf-app-%JAR_VERSION%.jar target\jpackage\input >nul
copy /y app\target\lib\*.jar target\jpackage\input >nul
set TYPE=app-image
set WINOPTS=
rem start-menu entry and shortcut: installers only (jpackage refuses them for an app image)
if "%1"=="installer" set TYPE=msi
rem a fixed upgrade code: a newer .msi replaces the installed one instead of installing beside it
if "%1"=="installer" set WINOPTS=--win-menu --win-shortcut-prompt --win-upgrade-uuid 6c1f5d0e-7b2a-4f3e-9a8d-2e4b7c9d1a53
if exist target\dist rmdir /s /q target\dist
set ICON=
if exist ..\packaging\windows\icon.ico set ICON=--icon ..\packaging\windows\icon.ico
jpackage --type %TYPE% --name "TornadoVM Performance Toolkit" --app-version %VERSION% --vendor "Beehive Lab" ^
  --input target\jpackage\input --main-jar tornado-perf-app-%JAR_VERSION%.jar ^
  --main-class uk.ac.manchester.tornado.perf.app.Launcher --dest target\dist --java-options "-Xmx2g" ^
  --add-launcher tornado-perf=cli-launcher.properties ^
  --add-modules %MODULES% --jlink-options "--strip-debug --no-header-files --no-man-pages --strip-native-commands" ^
  %ICON% %WINOPTS%
echo Built in java\target\dist
