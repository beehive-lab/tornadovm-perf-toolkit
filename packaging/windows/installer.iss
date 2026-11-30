; SPDX-License-Identifier: Apache-2.0
; Inno Setup script: wraps the PyInstaller one-folder build into a per-user installer.
; Build: iscc /DAppVersion=0.1.0 packaging\windows\installer.iss
#ifndef AppVersion
  #define AppVersion "0.1.0"
#endif

[Setup]
AppId={{6C2B1B3C-3E12-4AB5-B7CF-7F5771A28CA1}
AppName=TornadoVM Performance Toolkit
AppVersion={#AppVersion}
AppPublisher=Beehive Lab, The University of Manchester
AppPublisherURL=https://github.com/beehive-lab/tornadovm-perf-toolkit
DefaultDirName={localappdata}\Programs\TornadoVM Performance Toolkit
DefaultGroupName=TornadoVM Performance Toolkit
PrivilegesRequired=lowest
OutputDir=..\..\dist
OutputBaseFilename=TornadoVM-Performance-Toolkit-{#AppVersion}-windows-x64-setup
Compression=lzma2
SolidCompression=yes
LicenseFile=..\..\LICENSE
WizardStyle=modern
ArchitecturesInstallIn64BitMode=x64compatible

[Files]
Source: "..\..\dist\TornadoVM Performance Toolkit\*"; DestDir: "{app}"; Flags: recursesubdirs ignoreversion
Source: "..\..\THIRD_PARTY_NOTICES.md"; DestDir: "{app}"

[Icons]
Name: "{group}\TornadoVM Performance Toolkit"; Filename: "{app}\tornadovm-perf-toolkit.exe"
Name: "{userdesktop}\TornadoVM Performance Toolkit"; Filename: "{app}\tornadovm-perf-toolkit.exe"; Tasks: desktopicon

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; Flags: unchecked

[Run]
Filename: "{app}\tornadovm-perf-toolkit.exe"; Description: "Start TornadoVM Performance Toolkit"; Flags: nowait postinstall skipifsilent
