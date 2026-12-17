' JARVIS Community Hub launcher — starts the bundled Node runtime hidden.
' Lives next to node_runtime\, core\ and data\, so no absolute paths are stored.
' The installer creates lan-mode.flag for a server / phone-add-on install; after setup
' the saved network choice is authoritative.
On Error Resume Next
Set sh = CreateObject("WScript.Shell")
Set fso = CreateObject("Scripting.FileSystemObject")
base = fso.GetParentFolderName(WScript.ScriptFullName)
sh.CurrentDirectory = base
host = "127.0.0.1"
If fso.FileExists(base & "\lan-mode.flag") Then host = "0.0.0.0"
node = base & "\node_runtime\node.exe"
server = base & "\core\server.mjs"
If Not fso.FileExists(node) Or Not fso.FileExists(server) Then WScript.Quit 2
cmd = """" & node & """ """ & server & """ --install-dir """ & base & """ --data """ & base & "\data"" --host " & host
sh.Run cmd, 0, False
