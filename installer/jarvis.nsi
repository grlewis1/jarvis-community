; JARVIS Community Edition — Windows installer (NSIS 3)
; Build from installer/ after scripts/build-windows.ps1 has staged payloads:
;   makensis /DVERSION=0.1.0 jarvis.nsi
; Silent / upgrade flags:
;   /S /MODE=pc|server /DESKTOP=1|0 /ADDONS=mobile,watch /AUTOSTART=1|0 /NOOPEN=1 /D=C:\path
; Uninstaller flags: /S /PURGEDATA=1

Unicode True
SetCompressor /SOLID lzma
SetCompressorDictSize 64

!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "FileFunc.nsh"
!include "StrFunc.nsh"
!include "Sections.nsh"

${Using:StrFunc} StrStr
${Using:StrFunc} StrTrimNewLines
${Using:StrFunc} UnStrTrimNewLines

!ifndef VERSION
  !define VERSION "0.1.0"
!endif
!define APPNAME "JARVIS Community"
!define PUBLISHER "JARVIS Community"
!define UNINSTKEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\JARVIS Community"
!define APPKEY "Software\JARVIS Community"
!define TASKNAME "JARVIS Community Hub"

Name "${APPNAME} ${VERSION}"
OutFile "..\dist\Jarvis-Setup-${VERSION}.exe"
InstallDir "$LOCALAPPDATA\Programs\JARVIS Community"
InstallDirRegKey HKCU "${APPKEY}" "InstallDir"
RequestExecutionLevel user
ShowInstDetails show
ShowUninstDetails show
BrandingText "${APPNAME} ${VERSION}"

VIProductVersion "${VERSION}.0"
VIAddVersionKey /LANG=1033 "ProductName" "${APPNAME}"
VIAddVersionKey /LANG=1033 "ProductVersion" "${VERSION}"
VIAddVersionKey /LANG=1033 "FileVersion" "${VERSION}.0"
VIAddVersionKey /LANG=1033 "FileDescription" "JARVIS Community Edition installer"
VIAddVersionKey /LANG=1033 "CompanyName" "${PUBLISHER}"
VIAddVersionKey /LANG=1033 "LegalCopyright" "JARVIS Community Edition contributors"

!define MUI_ICON "stage\icon.ico"
!define MUI_UNICON "stage\icon.ico"
!define MUI_ABORTWARNING
!define MUI_WELCOMEPAGE_TITLE "Welcome to JARVIS Community"
!define MUI_WELCOMEPAGE_TEXT "This installs a self-hosted JARVIS on this PC or server.$\r$\n$\r$\nYou choose where it installs, whether this is a PC or a server, and which optional add-ons to include. A setup wizard then connects your own AI provider and optional services.$\r$\n$\r$\nYour existing JARVIS is not touched by this installer."
!define MUI_DIRECTORYPAGE_TEXT_TOP "Choose where JARVIS is installed. Settings, memory and conversations live in a 'data' folder inside this location, so this is also where your data lives. Pick any writable folder."
!define MUI_COMPONENTSPAGE_TEXT_TOP "Choose the profile and optional add-ons. PC installs start at sign-in; Windows server mode starts at boot. The mobile/watch packages are installed on your devices via the hub's QR/download page, not pushed automatically. Watch requires the phone app."
!define MUI_COMPONENTSPAGE_TEXT_DESCRIPTION_TITLE "What these options mean"
!define MUI_FINISHPAGE_TITLE "JARVIS is installed"
!define MUI_FINISHPAGE_TEXT "JARVIS is installed. The setup wizard should now be open in your browser. If it is not, use the JARVIS HUD shortcut in the Start menu.$\r$\n$\r$\nThe wizard connects your own AI models and optional Home Assistant. Nothing is sent anywhere until you configure a provider."
!define MUI_FINISHPAGE_NOAUTOCLOSE

!insertmacro MUI_PAGE_WELCOME
!insertmacro MUI_PAGE_DIRECTORY
!insertmacro MUI_PAGE_COMPONENTS
!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_PAGE_FINISH

!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES

!insertmacro MUI_LANGUAGE "English"

Var /GLOBAL NoOpen
Var /GLOBAL PurgeData
Var /GLOBAL ServerTaskStarted

; ── Sections ────────────────────────────────────────────────────────────────
Section "JARVIS core (required)" SecCore
  SectionIn RO

  ; Server mode needs real elevation. Check before writing any files.
  Call EnsureAdminForServer
  Call StopHub

  SetOutPath "$INSTDIR"
  File "stage\icon.ico"
  File "helpers\JarvisHub.vbs"
  File "helpers\Open-Hud.ps1"
  File "helpers\Open-Desktop.ps1"
  File "helpers\Allow-LAN.ps1"
  File "helpers\Register-ServerTask.ps1"
  File "helpers\Wait-Jarvis.ps1"

  SetOutPath "$INSTDIR\core"
  File /r "stage\core\*.*"
  SetOutPath "$INSTDIR\node_runtime"
  File /r "stage\node_runtime\*.*"
  SetOutPath "$INSTDIR\docs"
  File /r "stage\docs\*.*"
  SetOutPath "$INSTDIR\runners"
  File /r "stage\runners\*.*"
  SetOutPath "$INSTDIR"
  File "stage\README.md"
  File "stage\LICENSE"
  File "stage\THIRD-PARTY-NOTICES.md"
  CreateDirectory "$INSTDIR\data"

  WriteUninstaller "$INSTDIR\Uninstall.exe"

  WriteRegStr HKCU "${APPKEY}" "InstallDir" "$INSTDIR"
  WriteRegStr HKCU "${APPKEY}" "Version" "${VERSION}"
  WriteRegStr HKCU "${UNINSTKEY}" "DisplayName" "${APPNAME}"
  WriteRegStr HKCU "${UNINSTKEY}" "DisplayVersion" "${VERSION}"
  WriteRegStr HKCU "${UNINSTKEY}" "Publisher" "${PUBLISHER}"
  WriteRegStr HKCU "${UNINSTKEY}" "InstallLocation" "$INSTDIR"
  WriteRegStr HKCU "${UNINSTKEY}" "DisplayIcon" "$INSTDIR\icon.ico"
  WriteRegStr HKCU "${UNINSTKEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
  WriteRegDWORD HKCU "${UNINSTKEY}" "NoModify" 1
  WriteRegDWORD HKCU "${UNINSTKEY}" "NoRepair" 1
SectionEnd

Section "Desktop HUD (this PC)" SecDesktop
  SetOutPath "$INSTDIR\desktop"
  File "stage\desktop\JarvisHud.exe"
SectionEnd

Section /o "Mobile add-on (Android)" SecMobile
  SetOutPath "$INSTDIR\addons"
  File "/oname=Jarvis-Android.apk" "stage\addons\Jarvis-Android.apk"
  File "/oname=android.json" "stage\addons\android.json"
SectionEnd

Section /o "Watch add-on (Wear OS)" SecWatch
  SetOutPath "$INSTDIR\addons"
  File "/oname=Jarvis-Wear.apk" "stage\addons\Jarvis-Wear.apk"
  ; The watch is a companion to the phone app, so include the Android package too.
  File "/oname=Jarvis-Android.apk" "stage\addons\Jarvis-Android.apk"
  File "/oname=android.json" "stage\addons\android.json"
SectionEnd

Section /o "Windows server mode (start at boot, LAN access)" SecServer
  ; Applied in FinalizeInstall; the section exists for the component choice.
SectionEnd

Section "Start JARVIS automatically" SecAuto
  ; Applied in FinalizeInstall.
SectionEnd

LangString DESC_SecCore ${LANG_ENGLISH} "The JARVIS hub, web HUD, setup wizard, documentation and bundled Node runtime. Required."
LangString DESC_SecDesktop ${LANG_ENGLISH} "Install the optional thin Windows desktop client (tray, hotkey, native window). It needs a running hub."
LangString DESC_SecMobile ${LANG_ENGLISH} "Include the Android phone package (APK) for chat, voice, notifications and approvals. You install it on the phone via the hub's QR/download page."
LangString DESC_SecWatch ${LANG_ENGLISH} "Include the Wear OS watch package. Requires the Android phone app. Wear installation needs ADB sideloading or an internal-testing track."
LangString DESC_SecServer ${LANG_ENGLISH} "Run JARVIS as a Windows boot task, listening for other devices on your network. Requires running this installer as Administrator. Leave this off for a normal PC install."
LangString DESC_SecAuto ${LANG_ENGLISH} "Start the local hub automatically when you sign in (PC) or when Windows boots (server). You can change this later by running the installer again."

!insertmacro MUI_FUNCTION_DESCRIPTION_BEGIN
  !insertmacro MUI_DESCRIPTION_TEXT ${SecCore} $(DESC_SecCore)
  !insertmacro MUI_DESCRIPTION_TEXT ${SecDesktop} $(DESC_SecDesktop)
  !insertmacro MUI_DESCRIPTION_TEXT ${SecMobile} $(DESC_SecMobile)
  !insertmacro MUI_DESCRIPTION_TEXT ${SecWatch} $(DESC_SecWatch)
  !insertmacro MUI_DESCRIPTION_TEXT ${SecServer} $(DESC_SecServer)
  !insertmacro MUI_DESCRIPTION_TEXT ${SecAuto} $(DESC_SecAuto)
!insertmacro MUI_FUNCTION_DESCRIPTION_END

; ── Installer init ──────────────────────────────────────────────────────────
Function .onInit
  SetShellVarContext current
  InitPluginsDir
  File /oname=$PLUGINSDIR\Check-Admin.ps1 "helpers\Check-Admin.ps1"

  ; Defaults on a new install: PC + desktop + auto-start; server/APKs off.
  SectionSetFlags ${SecDesktop} 1
  SectionSetFlags ${SecServer} 0
  SectionSetFlags ${SecMobile} 0
  SectionSetFlags ${SecWatch} 0
  SectionSetFlags ${SecAuto} 1
  StrCpy $ServerTaskStarted "0"
  StrCpy $NoOpen ""
  StrCpy $PurgeData ""

  ${GetParameters} $R0

  ; If an existing install is found, start from its components.
  ${If} ${FileExists} "$INSTDIR\install-mode.txt"
    FileOpen $0 "$INSTDIR\install-mode.txt" r
    FileRead $0 $1
    FileClose $0
    ${StrTrimNewLines} $1 $1
    ${If} $1 == "server"
      SectionSetFlags ${SecServer} 1
    ${Else}
      SectionSetFlags ${SecServer} 0
    ${EndIf}
    ${If} ${FileExists} "$INSTDIR\autostart.txt"
      FileOpen $0 "$INSTDIR\autostart.txt" r
      FileRead $0 $1
      FileClose $0
      ${StrTrimNewLines} $1 $1
      ${If} $1 == "1"
        SectionSetFlags ${SecAuto} 1
      ${Else}
        SectionSetFlags ${SecAuto} 0
      ${EndIf}
    ${EndIf}
    ${If} ${FileExists} "$INSTDIR\desktop\JarvisHud.exe"
      SectionSetFlags ${SecDesktop} 1
    ${Else}
      SectionSetFlags ${SecDesktop} 0
    ${EndIf}
    ${If} ${FileExists} "$INSTDIR\addons\Jarvis-Android.apk"
      SectionSetFlags ${SecMobile} 1
    ${Else}
      SectionSetFlags ${SecMobile} 0
    ${EndIf}
    ${If} ${FileExists} "$INSTDIR\addons\Jarvis-Wear.apk"
      SectionSetFlags ${SecWatch} 1
    ${Else}
      SectionSetFlags ${SecWatch} 0
    ${EndIf}
  ${EndIf}

  ; Explicit command-line overrides (used by the hub upgrader and scripted installs).
  ${GetOptions} $R0 "/MODE=" $R1
  ${If} $R1 == "server"
    SectionSetFlags ${SecServer} 1
  ${ElseIf} $R1 == "pc"
    SectionSetFlags ${SecServer} 0
  ${EndIf}

  ${GetOptions} $R0 "/DESKTOP=" $R1
  ${If} $R1 == "1"
    SectionSetFlags ${SecDesktop} 1
  ${ElseIf} $R1 == "0"
    SectionSetFlags ${SecDesktop} 0
  ${EndIf}

  ${GetOptions} $R0 "/AUTOSTART=" $R1
  ${If} $R1 == "1"
    SectionSetFlags ${SecAuto} 1
  ${ElseIf} $R1 == "0"
    SectionSetFlags ${SecAuto} 0
  ${EndIf}

  ${GetOptions} $R0 "/ADDONS=" $R1
  ${If} $R1 != ""
    SectionSetFlags ${SecMobile} 0
    SectionSetFlags ${SecWatch} 0
    ${StrStr} $R2 $R1 "mobile"
    ${If} $R2 != ""
      SectionSetFlags ${SecMobile} 1
    ${EndIf}
    ${StrStr} $R2 $R1 "android"
    ${If} $R2 != ""
      SectionSetFlags ${SecMobile} 1
    ${EndIf}
    ${StrStr} $R2 $R1 "watch"
    ${If} $R2 != ""
      SectionSetFlags ${SecWatch} 1
    ${EndIf}
  ${EndIf}

  ${GetOptions} $R0 "/NOOPEN=" $R1
  StrCpy $NoOpen $R1
  ${GetOptions} $R0 "/PURGEDATA=" $R1
  StrCpy $PurgeData $R1
FunctionEnd

Function un.onInit
  SetShellVarContext current
  ${GetParameters} $R0
  ${GetOptions} $R0 "/PURGEDATA=" $R1
  StrCpy $PurgeData $R1
FunctionEnd

; ── Installer helpers ───────────────────────────────────────────────────────
Function StopHub
  nsExec::ExecToLog 'schtasks /End /TN "${TASKNAME}"'
  Pop $0
  ${If} ${FileExists} "$INSTDIR\data\hub.pid"
    FileOpen $0 "$INSTDIR\data\hub.pid" r
    FileRead $0 $1
    FileClose $0
    ${StrTrimNewLines} $1 $1
    ${If} $1 != ""
      nsExec::ExecToLog '"$SYSDIR\taskkill.exe" /PID $1 /F'
      Pop $0
    ${EndIf}
  ${EndIf}
  Sleep 600
FunctionEnd

Function EnsureAdminForServer
  SectionGetFlags ${SecServer} $0
  IntOp $0 $0 & 1
  ${If} $0 == 1
    nsExec::ExecToStack '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "$PLUGINSDIR\Check-Admin.ps1"'
    Pop $1
    Pop $2
    ${If} $1 != 0
      MessageBox MB_ICONSTOP "Windows server mode needs Administrator rights. Close this installer, right-click it and choose 'Run as administrator' (or run it from an Administrator terminal), then try again. If you only want JARVIS on this PC, untick 'Windows server mode'." /SD IDOK
      Abort
    ${EndIf}
  ${EndIf}
FunctionEnd

Function WriteMarker
  ; $0 = filename, $1 = content
  FileOpen $2 "$INSTDIR\$0" w
  FileWrite $2 $1
  FileClose $2
FunctionEnd

Function StartHub
  ${If} $ServerTaskStarted == "1"
    Return
  ${EndIf}
  nsExec::ExecToLog '"$SYSDIR\wscript.exe" "$INSTDIR\JarvisHub.vbs"'
  Pop $0
FunctionEnd

Function FinalizeInstall
  SectionGetFlags ${SecServer} $0
  IntOp $0 $0 & 1
  ${If} $0 == 1
    StrCpy $R4 "server"
    StrCpy $R6 "1"
  ${Else}
    StrCpy $R4 "pc"
    StrCpy $R6 "0"
  ${EndIf}
  SectionGetFlags ${SecAuto} $0
  IntOp $0 $0 & 1
  ${If} $0 == 1
    StrCpy $R5 "1"
  ${Else}
    StrCpy $R5 "0"
  ${EndIf}
  SectionGetFlags ${SecMobile} $0
  IntOp $0 $0 & 1
  IntOp $R6 $R6 | $0
  SectionGetFlags ${SecWatch} $0
  IntOp $0 $0 & 1
  IntOp $R6 $R6 | $0
  ; R6 is now 1 if LAN/other-device access is needed for the first run.
  ${If} $R6 == 1
    StrCpy $0 "lan-mode.flag"
    StrCpy $1 "1"
    Call WriteMarker
  ${Else}
    Delete "$INSTDIR\lan-mode.flag"
  ${EndIf}
  StrCpy $0 "install-mode.txt"
  StrCpy $1 $R4
  Call WriteMarker
  StrCpy $0 "autostart.txt"
  StrCpy $1 $R5
  Call WriteMarker
  ; Preserve the LAN decision across updates even if mode detection fails.
  ${If} $R6 == 1
    StrCpy $R7 "1"
  ${Else}
    StrCpy $R7 "0"
  ${EndIf}

  CreateDirectory "$SMPROGRAMS\JARVIS Community"
  CreateShortcut "$SMPROGRAMS\JARVIS Community\JARVIS HUD.lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$INSTDIR\Open-Hud.ps1"' "$INSTDIR\icon.ico" 0 SW_SHOWNORMAL "" "Open JARVIS in your browser"
  CreateShortcut "$SMPROGRAMS\JARVIS Community\Start JARVIS.lnk" "$SYSDIR\wscript.exe" '"$INSTDIR\JarvisHub.vbs"' "$INSTDIR\icon.ico" 0 SW_SHOWNORMAL "" "Start the JARVIS hub"
  CreateShortcut "$SMPROGRAMS\JARVIS Community\Uninstall JARVIS.lnk" "$INSTDIR\Uninstall.exe" "" "$INSTDIR\icon.ico" 0
  CreateShortcut "$SMPROGRAMS\JARVIS Community\Documentation.lnk" "$INSTDIR\docs" "" "$INSTDIR\icon.ico" 0
  ${If} ${FileExists} "$INSTDIR\desktop\JarvisHud.exe"
    CreateShortcut "$SMPROGRAMS\JARVIS Community\JARVIS Desktop.lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$INSTDIR\Open-Desktop.ps1"' "$INSTDIR\desktop\JarvisHud.exe" 0 SW_SHOWNORMAL "" "Open the JARVIS desktop HUD"
    CreateShortcut "$DESKTOP\JARVIS HUD.lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$INSTDIR\Open-Desktop.ps1"' "$INSTDIR\desktop\JarvisHud.exe" 0 SW_SHOWNORMAL "" "Open JARVIS"
    CreateShortcut "$SMPROGRAMS\JARVIS Community\JARVIS in browser.lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$INSTDIR\Open-Hud.ps1"' "$INSTDIR\icon.ico" 0 SW_SHOWNORMAL "" "Open JARVIS in your browser"
  ${Else}
    CreateShortcut "$DESKTOP\JARVIS HUD.lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "$INSTDIR\Open-Hud.ps1"' "$INSTDIR\icon.ico" 0 SW_SHOWNORMAL "" "Open JARVIS"
  ${EndIf}

  ; Add-on users may need the Windows firewall to let phones reach the hub.
  ${If} $R6 == 1
    CreateShortcut "$SMPROGRAMS\JARVIS Community\Allow phone access (Windows Firewall).lnk" "$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" '-NoProfile -ExecutionPolicy Bypass -File "$INSTDIR\Allow-LAN.ps1"' "$INSTDIR\icon.ico" 0
    ; If elevated this adds the rule now; non-admin PC installs use the shortcut.
    nsExec::ExecToLog '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "$INSTDIR\Allow-LAN.ps1" -Quiet'
    Pop $0
  ${EndIf}

  ; Auto-start: boot task for server, sign-in shortcut for PC.
  ${If} $R5 == "1"
    ${If} $R4 == "server"
      nsExec::ExecToStack '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "$INSTDIR\Register-ServerTask.ps1" -InstallDir "$INSTDIR"'
      Pop $0
      Pop $1
      ${If} $0 == 0
        StrCpy $ServerTaskStarted "1"
        Delete "$SMSTARTUP\JARVIS Community Hub.lnk"
      ${Else}
        StrCpy $ServerTaskStarted "0"
        MessageBox MB_ICONEXCLAMATION "JARVIS files are installed, but the Windows boot task could not be created. Run the installer as Administrator to enable server mode." /SD IDOK
      ${EndIf}
    ${Else}
      CreateShortcut "$SMSTARTUP\JARVIS Community Hub.lnk" "$SYSDIR\wscript.exe" '"$INSTDIR\JarvisHub.vbs"' "$INSTDIR\icon.ico" 0 SW_SHOWNORMAL "" "Start JARVIS at sign-in"
      nsExec::ExecToLog 'schtasks /Delete /TN "${TASKNAME}" /F'
      Pop $0
    ${EndIf}
  ${Else}
    Delete "$SMSTARTUP\JARVIS Community Hub.lnk"
    nsExec::ExecToLog 'schtasks /Delete /TN "${TASKNAME}" /F'
    Pop $0
  ${EndIf}

  Call StartHub

  ${If} $NoOpen != "1"
    IfSilent done_opening
    Call WaitForHub
    ExecShell "open" "http://127.0.0.1:8099/setup"
    done_opening:
  ${EndIf}
FunctionEnd

Function WaitForHub
  nsExec::ExecToStack '"$SYSDIR\WindowsPowerShell\v1.0\powershell.exe" -NoProfile -ExecutionPolicy Bypass -File "$INSTDIR\Wait-Jarvis.ps1"'
  Pop $0
  Pop $1
  ${If} $0 != 0
    MessageBox MB_ICONEXCLAMATION "JARVIS was installed, but the local hub did not answer yet. It may need a moment to start, or port 8099 may already be in use. Check $INSTDIR\data\hub.log." /SD IDOK
  ${EndIf}
FunctionEnd

Function .onInstSuccess
  Call FinalizeInstall
FunctionEnd

; ── Uninstaller ─────────────────────────────────────────────────────────────
Section "Uninstall"
  nsExec::ExecToLog 'schtasks /End /TN "${TASKNAME}"'
  Pop $0
  ${If} ${FileExists} "$INSTDIR\data\hub.pid"
    FileOpen $0 "$INSTDIR\data\hub.pid" r
    FileRead $0 $1
    FileClose $0
    ${UnStrTrimNewLines} $1 $1
    ${If} $1 != ""
      nsExec::ExecToLog '"$SYSDIR\taskkill.exe" /PID $1 /F'
      Pop $0
    ${EndIf}
  ${EndIf}
  Sleep 500
  Delete "$SMSTARTUP\JARVIS Community Hub.lnk"
  nsExec::ExecToLog 'schtasks /Delete /TN "${TASKNAME}" /F'
  Pop $0
  nsExec::ExecToLog 'netsh advfirewall firewall delete rule name="JARVIS Community Hub (LAN)"'
  Pop $0

  Delete "$DESKTOP\JARVIS HUD.lnk"
  RMDir /r "$SMPROGRAMS\JARVIS Community"

  DeleteRegKey HKCU "${UNINSTKEY}"
  DeleteRegKey HKCU "${APPKEY}"

  ; Keep user data unless explicitly requested.
  ${If} $PurgeData == "1"
    Goto purge_data
  ${EndIf}
  IfSilent keep_data
  MessageBox MB_YESNO|MB_ICONEXCLAMATION "Also delete your JARVIS data? This permanently removes conversations, memory, API keys, Home Assistant tokens and settings in:$\r$\n$INSTDIR\data$\r$\n$\r$\nChoose No to keep your data for a later reinstall." IDYES purge_data IDNO keep_data
  purge_data:
    RMDir /r "$INSTDIR\data"
  keep_data:

  RMDir /r "$INSTDIR\core"
  RMDir /r "$INSTDIR\node_runtime"
  RMDir /r "$INSTDIR\desktop"
  RMDir /r "$INSTDIR\addons"
  RMDir /r "$INSTDIR\docs"
  RMDir /r "$INSTDIR\runners"
  Delete "$INSTDIR\JarvisHub.vbs"
  Delete "$INSTDIR\Open-Hud.ps1"
  Delete "$INSTDIR\Open-Desktop.ps1"
  Delete "$INSTDIR\Allow-LAN.ps1"
  Delete "$INSTDIR\Register-ServerTask.ps1"
  Delete "$INSTDIR\Wait-Jarvis.ps1"
  Delete "$INSTDIR\Check-Admin.ps1"
  Delete "$INSTDIR\icon.ico"
  Delete "$INSTDIR\README.md"
  Delete "$INSTDIR\LICENSE"
  Delete "$INSTDIR\THIRD-PARTY-NOTICES.md"
  Delete "$INSTDIR\install-mode.txt"
  Delete "$INSTDIR\autostart.txt"
  Delete "$INSTDIR\lan-mode.flag"
  Delete "$INSTDIR\Uninstall.exe"
  RMDir "$INSTDIR"
SectionEnd
