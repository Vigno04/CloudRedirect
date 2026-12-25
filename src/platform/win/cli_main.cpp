// cloud_redirect_cli.exe - Windows CLI wrapper for cloud_redirect.dll
// This tiny executable loads the DLL and calls the CLI entry point.

#define WIN32_LEAN_AND_MEAN
#include <Windows.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

typedef int (*CliMainFn)(int argc, char** argv);

int main(int argc, char** argv) {
    // Load the DLL from the same directory as this executable (supports long paths).
    std::wstring exePath(1024, L'\0');
    DWORD len = GetModuleFileNameW(nullptr, exePath.data(), static_cast<DWORD>(exePath.size()));
    while (len >= exePath.size() - 1 && exePath.size() < 32768) {
        exePath.resize(exePath.size() * 2);
        len = GetModuleFileNameW(nullptr, exePath.data(), static_cast<DWORD>(exePath.size()));
    }
    if (len == 0 || len >= exePath.size()) {
        fprintf(stderr, "Error: Cannot determine executable path\n");
        return 1;
    }
    exePath.resize(len);

    size_t lastSlash = exePath.find_last_of(L"\\/");
    std::wstring dllPath = (lastSlash != std::wstring::npos)
        ? exePath.substr(0, lastSlash + 1) + L"cloud_redirect.dll"
        : L"cloud_redirect.dll";

    HMODULE hDll = LoadLibraryW(dllPath.c_str());
    if (!hDll) {
        fprintf(stderr, "Error: Cannot load cloud_redirect.dll (error %lu)\n", GetLastError());
        return 1;
    }

    CliMainFn cliMain = (CliMainFn)GetProcAddress(hDll, "CloudRedirect_CliMain");
    if (!cliMain) {
        fprintf(stderr, "Error: Cannot find CloudRedirect_CliMain in DLL\n");
        FreeLibrary(hDll);
        return 1;
    }

    int exitCode;
    if (argc >= 2 && strcmp(argv[1], "--cli") == 0) {
        exitCode = cliMain(argc, argv);
    } else {
        std::vector<char*> newArgv;
        newArgv.reserve(static_cast<size_t>(argc) + 2);
        newArgv.push_back(argv[0]);
        newArgv.push_back(const_cast<char*>("--cli"));
        for (int i = 1; i < argc; i++) {
            newArgv.push_back(argv[i]);
        }
        newArgv.push_back(nullptr);
        exitCode = cliMain(argc + 1, newArgv.data());
    }

    FreeLibrary(hDll);
    return exitCode;
}
