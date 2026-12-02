; Inno Setup script for iMirror Windows x64 Installer
#ifndef AppVersion
  #define AppVersion "1.0.0"
#endif

[Setup]
AppId={{8E9B7F5C-2B6E-4D1C-9B83-A1E3D21F04A1}
AppName=iMirror
AppVersion={#AppVersion}
AppVerName=iMirror {#AppVersion}
AppPublisher=iMirror Open Source
AppPublisherURL=https://github.com/HoanggTuann/iMirror
AppSupportURL=https://github.com/HoanggTuann/iMirror
DefaultDirName={autopf}\iMirror
DefaultGroupName=iMirror
AllowNoIcons=yes
LicenseFile=..\..\LICENSE
OutputDir=..\..\release
OutputBaseFilename=iMirror-{#AppVersion}-Windows-x64-Setup
SetupIconFile=..\..\desktop\build\iMirror.ico
UninstallDisplayIcon={app}\iMirror.exe
Compression=lzma2/ultra64
SolidCompression=yes
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
WizardStyle=modern
PrivilegesRequired=lowest
PrivilegesRequiredOverridesAllowed=dialog

[Languages]
Name: "english"; MessagesFile: "compiler:Default.isl"

[Tasks]
Name: "desktopicon"; Description: "{cm:CreateDesktopIcon}"; GroupDescription: "{cm:AdditionalIcons}"
Name: "firewall"; Description: "Allow iMirror through Windows Defender Firewall (recommended for iOS/macOS AirPlay discovery)"; GroupDescription: "Network:"; Check: IsAdminInstallMode

[Files]
Source: "..\..\desktop\build\jpackage-out\iMirror\*"; DestDir: "{app}"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\iMirror"; Filename: "{app}\iMirror.exe"
Name: "{group}\{cm:UninstallProgram,iMirror}"; Filename: "{uninstallexe}"
Name: "{autodesktop}\iMirror"; Filename: "{app}\iMirror.exe"; Tasks: desktopicon

[Run]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""iMirror AirPlay Receiver"""; Flags: runhidden; Tasks: firewall; Check: IsAdminInstallMode
Filename: "netsh"; Parameters: "advfirewall firewall add rule name=""iMirror AirPlay Receiver"" dir=in action=allow program=""{app}\iMirror.exe"" enable=yes profile=any"; Flags: runhidden; Tasks: firewall; Check: IsAdminInstallMode
Filename: "{app}\iMirror.exe"; Description: "{cm:LaunchProgram,iMirror}"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "netsh"; Parameters: "advfirewall firewall delete rule name=""iMirror AirPlay Receiver"""; Flags: runhidden; RunOnceId: "RemoveIMirrorFirewallRule"; Check: IsAdminInstallMode
