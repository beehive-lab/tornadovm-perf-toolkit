; SPDX-License-Identifier: Apache-2.0
; The Windows installer, tornado-perf-<version>-setup.exe (java/dist.sh, with NSIS 3: makensis, zlib license). It
; installs the files of the .zip for the current user, without administrator rights: a Start menu entry, tornado-perf on
; the user's PATH, and an uninstaller. Silent: /S. No Java runtime: the toolkit runs on the user's own JDK 21+.
; Defines: VERSION, STAGE (the unpacked .zip), LAUNCHER (the .exe of launcher.c), OUT, ROOT (the repository).
; For signing (java/setup.sh, NSIS 3.08+): UNINSTALLER_OUT writes the uninstaller to a file, UNINSTALLER_IN uses that
; file, now signed, in its place.
Unicode true
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "WinMessages.nsh"
!define TITLE "TornadoVM Performance Toolkit"
!define UNINSTALL "Software\Microsoft\Windows\CurrentVersion\Uninstall\TornadoVMPerformanceToolkit"

Name "${TITLE}"
OutFile "${OUT}"
SetCompressor /SOLID zlib  ; not lzma: its module is under the CPL
RequestExecutionLevel user
InstallDir "$LOCALAPPDATA\Programs\${TITLE}"
InstallDirRegKey HKCU "${UNINSTALL}" "InstallLocation"
VIProductVersion "${VERSION}.0"
VIAddVersionKey "ProductName" "${TITLE}"
VIAddVersionKey "ProductVersion" "${VERSION}"
VIAddVersionKey "FileVersion" "${VERSION}"
VIAddVersionKey "FileDescription" "${TITLE} setup"
VIAddVersionKey "LegalCopyright" "The TornadoVM Performance Toolkit authors, Apache License 2.0"

!ifdef UNINSTALLER_OUT
  !uninstfinalize 'cp "%1" "${UNINSTALLER_OUT}"' = 0
!endif
!ifdef UNINSTALLER_IN
  !uninstfinalize 'cp "${UNINSTALLER_IN}" "%1"' = 0
!endif

!define MUI_ICON "${ROOT}/packaging/windows/icon.ico"
!define MUI_UNICON "${ROOT}/packaging/windows/icon.ico"
!define MUI_ABORTWARNING
!define MUI_COMPONENTSPAGE_SMALLDESC
!define MUI_FINISHPAGE_RUN "$INSTDIR\${TITLE}.exe"
!define MUI_FINISHPAGE_TEXT "The toolkit is installed. It needs a JDK 21 or later (for example from adoptium.net).$\r$\n$\r$\nIn a new terminal, tornado-perf is the command line."
!insertmacro MUI_PAGE_LICENSE "${ROOT}/LICENSE"
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "English"

; Removes the program's files and nothing else in the folder. A running toolkit keeps its files open: then nothing is
; changed (the folder cannot be renamed), and the user is asked to close it.
!macro RemoveFiles
  ${If} ${FileExists} "$INSTDIR\lib\*.*"
    RMDir /r "$INSTDIR\lib.old"
    ClearErrors
    Rename "$INSTDIR\lib" "$INSTDIR\lib.old"
    ${If} ${Errors}
      MessageBox MB_OK|MB_ICONEXCLAMATION "The toolkit is still open. Close it and try again." /SD IDOK
      SetErrorLevel 2
      Quit
    ${EndIf}
    RMDir /r "$INSTDIR\lib.old"
  ${EndIf}
  Delete "$INSTDIR\bin\tornado-perf"
  Delete "$INSTDIR\bin\tornado-perf.cmd"
  Delete "$INSTDIR\bin\tornadovm-perf-toolkit"
  Delete "$INSTDIR\bin\tornadovm-perf-toolkit.cmd"
  RMDir "$INSTDIR\bin"
  Delete "$INSTDIR\LICENSE"
  Delete "$INSTDIR\NOTICE"
  Delete "$INSTDIR\README.txt"
  Delete "$INSTDIR\THIRD_PARTY_NOTICES.md"
  Delete "$INSTDIR\VERSION"
  Delete "$INSTDIR\${TITLE}.exe"
!macroend

!macro Path ACTION
  InitPluginsDir
  File "/oname=$PLUGINSDIR\path.ps1" "${ROOT}/java/distribution/windows/path.ps1"
  nsExec::ExecToLog '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "$PLUGINSDIR\path.ps1" ${ACTION} "$INSTDIR\bin"'
  Pop $0
  ${If} $0 != 0
    DetailPrint "The PATH was not changed. The command line is $INSTDIR\bin\tornado-perf.cmd"
  ${EndIf}
  SendMessage ${HWND_BROADCAST} ${WM_SETTINGCHANGE} 0 "STR:Environment" /TIMEOUT=5000
!macroend

Section "${TITLE}" SectionFiles
  SectionIn RO
  !insertmacro RemoveFiles
  SetOutPath "$INSTDIR"
  File /r "${STAGE}/*"
  File "/oname=${TITLE}.exe" "${LAUNCHER}"
  WriteUninstaller "$INSTDIR\uninstall.exe"
  CreateShortcut "$SMPROGRAMS\${TITLE}.lnk" "$INSTDIR\${TITLE}.exe"
  WriteRegStr HKCU "${UNINSTALL}" "DisplayName" "${TITLE}"
  WriteRegStr HKCU "${UNINSTALL}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINSTALL}" "DisplayIcon" "$INSTDIR\${TITLE}.exe"
  WriteRegStr HKCU "${UNINSTALL}" "Publisher" "Beehive Lab"
  WriteRegStr HKCU "${UNINSTALL}" "URLInfoAbout" "https://github.com/beehive-lab/tornadovm-perf-toolkit"
  WriteRegStr HKCU "${UNINSTALL}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINSTALL}" "UninstallString" '"$INSTDIR\uninstall.exe"'
  WriteRegStr HKCU "${UNINSTALL}" "QuietUninstallString" '"$INSTDIR\uninstall.exe" /S'
  WriteRegDWORD HKCU "${UNINSTALL}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINSTALL}" "NoRepair" 1
  SectionGetSize ${SectionFiles} $0
  WriteRegDWORD HKCU "${UNINSTALL}" "EstimatedSize" $0
SectionEnd

Section "tornado-perf on the PATH" SectionPath
  !insertmacro Path add
SectionEnd

Section "Uninstall"
  !insertmacro RemoveFiles
  !insertmacro Path remove
  Delete "$SMPROGRAMS\${TITLE}.lnk"
  Delete "$INSTDIR\uninstall.exe"
  RMDir "$INSTDIR"  ; stays when the user put something there; sessions and settings are elsewhere and stay too
  DeleteRegKey HKCU "${UNINSTALL}"
SectionEnd
