// SPDX-License-Identifier: Apache-2.0
// "TornadoVM Performance Toolkit.exe", the Start menu entry of the Windows installer: runs bin\tornadovm-perf-toolkit.cmd
// next to it without a console window. That script finds the JDK and starts the window; when it fails (no JDK 21+), its
// message is shown in a dialog, or written to stderr with TORNADO_PERF_DIALOG=0 (tests).
#define UNICODE
#define _UNICODE
#include <windows.h>
#include <shellapi.h>
#include <shlwapi.h>
#include <stdio.h>
#include <wchar.h>

#define TITLE L"TornadoVM Performance Toolkit"
#define MAX_COMMAND 32000

static int fail(const wchar_t *message, int code) {
    wchar_t dialog[8] = L"";
    GetEnvironmentVariableW(L"TORNADO_PERF_DIALOG", dialog, 8);
    if (wcscmp(dialog, L"0") == 0) {
        char out[8192];
        int n = WideCharToMultiByte(CP_UTF8, 0, message, -1, out, sizeof out, NULL, NULL);
        DWORD written;
        if (n > 1) WriteFile(GetStdHandle(STD_ERROR_HANDLE), out, (DWORD) n - 1, &written, NULL);
        return code;
    }
    wchar_t text[4600];
    _snwprintf(text, 4599, L"%ls\n\nOpen the download page of a JDK (adoptium.net)?", message);
    text[4599] = 0;
    if (MessageBoxW(NULL, text, TITLE, MB_YESNO | MB_ICONWARNING) == IDYES)
        ShellExecuteW(NULL, L"open", L"https://adoptium.net", NULL, NULL, SW_SHOWNORMAL);
    return code;
}

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE previous, PWSTR arguments, int show) {
    (void) instance; (void) previous; (void) arguments; (void) show;
    static wchar_t self[MAX_COMMAND], shell[MAX_PATH], command[MAX_COMMAND];
    DWORD length = GetModuleFileNameW(NULL, self, MAX_COMMAND);
    if (length == 0 || length >= MAX_COMMAND) return 1;
    PathRemoveFileSpecW(self);
    UINT system = GetSystemDirectoryW(shell, MAX_PATH);
    if (system == 0 || system > MAX_PATH - 10) return 1;
    wcscat(shell, L"\\cmd.exe");
    // cmd /s /c removes the first and the last quote and runs the rest as it is
    int n = _snwprintf(command, MAX_COMMAND - 1, L"\"%ls\" /d /s /c \"\"%ls\\bin\\tornadovm-perf-toolkit.cmd\" %ls\"",
                       shell, self, PathGetArgsW(GetCommandLineW()));
    if (n < 0) return fail(L"The command line is too long.", 1);

    SECURITY_ATTRIBUTES inherit = {sizeof inherit, NULL, TRUE};
    HANDLE readEnd, writeEnd;
    if (!CreatePipe(&readEnd, &writeEnd, &inherit, 65536)) return 1;
    SetHandleInformation(readEnd, HANDLE_FLAG_INHERIT, 0);
    HANDLE nul = CreateFileW(L"NUL", GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &inherit, OPEN_EXISTING, 0, NULL);
    STARTUPINFOW start = {0};
    start.cb = sizeof start;
    start.dwFlags = STARTF_USESTDHANDLES;
    start.hStdInput = nul;
    start.hStdOutput = nul;
    start.hStdError = writeEnd;
    PROCESS_INFORMATION process;
    // in the user's folder: a process working in the installation folder would block its removal
    wchar_t home[MAX_PATH];
    DWORD has = GetEnvironmentVariableW(L"USERPROFILE", home, MAX_PATH);
    if (!CreateProcessW(shell, command, NULL, NULL, TRUE, CREATE_NO_WINDOW, NULL, has > 0 && has < MAX_PATH ? home : NULL, &start, &process))
        return fail(L"The toolkit cannot be started.", 1);
    CloseHandle(writeEnd);
    WaitForSingleObject(process.hProcess, INFINITE);
    DWORD code = 1;
    GetExitCodeProcess(process.hProcess, &code);
    if (code == 0) return 0;  // the window is open, in a process of its own

    // what the script said: only what is there, since the window may still hold the other end
    char bytes[4096];
    DWORD available = 0, got = 0;
    if (PeekNamedPipe(readEnd, NULL, 0, NULL, &available, NULL) && available > 0)
        ReadFile(readEnd, bytes, available < sizeof bytes ? available : sizeof bytes, &got, NULL);
    wchar_t message[4097];
    int chars = got > 0 ? MultiByteToWideChar(CP_OEMCP, 0, bytes, (int) got, message, 4096) : 0;
    while (chars > 0 && message[chars - 1] <= L' ') chars--;
    message[chars] = 0;
    return fail(chars > 0 ? message : L"The toolkit cannot be started.", (int) code);
}
