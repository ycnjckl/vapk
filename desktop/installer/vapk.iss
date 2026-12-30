#ifndef AppVersion
  #define AppVersion "2.0.6"
#endif

#ifndef StageDir
  #define StageDir "..\..\build\win-stage"
#endif

#ifndef OutputDir
  #define OutputDir "..\..\dist"
#endif

[Setup]
AppId={{8B3B7E57-6F4D-4A49-9C7D-2D9F63B1A4E2}
AppName=Vapk
AppVersion={#AppVersion}
AppVerName=Vapk {#AppVersion}
AppPublisher=Vapk
DefaultDirName={localappdata}\Programs\Vapk
DefaultGroupName=Vapk
DisableProgramGroupPage=yes
PrivilegesRequired=lowest
OutputDir={#OutputDir}
OutputBaseFilename=Vapk-Setup-{#AppVersion}-win64
SetupIconFile={#StageDir}\Vapk.ico
UninstallDisplayIcon={app}\Vapk.ico
Compression=lzma2/ultra64
SolidCompression=yes
WizardStyle=modern
ArchitecturesAllowed=x64compatible
ArchitecturesInstallIn64BitMode=x64compatible
CloseApplications=yes

[Tasks]
Name: "desktopicon"; Description: "Create a desktop shortcut"; GroupDescription: "Additional icons:"; Flags: unchecked
Name: "startup"; Description: "Start Vapk when Windows starts (minimized to tray)"; GroupDescription: "Startup:"; Flags: unchecked

[Files]
Source: "{#StageDir}\vapk-desktop.jar"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#StageDir}\Vapk.ico"; DestDir: "{app}"; Flags: ignoreversion
Source: "{#StageDir}\runtime\*"; DestDir: "{app}\runtime"; Flags: ignoreversion recursesubdirs createallsubdirs
Source: "{#StageDir}\jre\*"; DestDir: "{app}\jre"; Flags: ignoreversion recursesubdirs createallsubdirs

[Icons]
Name: "{group}\Vapk"; Filename: "{app}\jre\bin\javaw.exe"; Parameters: "-jar ""{app}\vapk-desktop.jar"""; WorkingDir: "{app}"; IconFilename: "{app}\Vapk.ico"
Name: "{group}\Uninstall Vapk"; Filename: "{uninstallexe}"
Name: "{autodesktop}\Vapk"; Filename: "{app}\jre\bin\javaw.exe"; Parameters: "-jar ""{app}\vapk-desktop.jar"""; WorkingDir: "{app}"; IconFilename: "{app}\Vapk.ico"; Tasks: desktopicon
Name: "{userstartup}\Vapk"; Filename: "{app}\jre\bin\javaw.exe"; Parameters: "-jar ""{app}\vapk-desktop.jar"" --minimized"; WorkingDir: "{app}"; IconFilename: "{app}\Vapk.ico"; Tasks: startup

[Run]
Filename: "{app}\jre\bin\javaw.exe"; Parameters: "-jar ""{app}\vapk-desktop.jar"""; Description: "Launch Vapk"; Flags: nowait postinstall skipifsilent

[UninstallRun]
Filename: "{app}\jre\bin\javaw.exe"; Parameters: "-jar ""{app}\vapk-desktop.jar"" --restore-proxy"; Flags: runhidden waituntilidle; RunOnceId: "restoreproxy"
