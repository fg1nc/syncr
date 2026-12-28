// Syncr in the Windows notification area: what macos/SyncrMenuBar is on a Mac.
//
// It is a client of the daemon and nothing more. It holds no passphrase and opens no repository: it reads
// the daemon's state from the control socket, sends the same verbs the command line sends, and starts the
// syncr.exe beside it when no daemon runs.
//
//   SyncrTray.exe                 start syncing, show the icon
//   SyncrTray.exe --login         the same, from the login task: never opens a browser
//   SyncrTray.exe --background    no icon: run the daemon without a console window until it ends
//   --config <directory>          the configuration directory, for a login task that inherits no environment

#ifndef UNICODE
#define UNICODE
#endif
#define _UNICODE
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <winsock2.h>
#include <afunix.h>
#include <windows.h>
#include <objidl.h>
#include <shellapi.h>
#include <windowsx.h>
#include <algorithm>
#include <atomic>
#include <filesystem>
#include <fstream>
#include <iterator>
#include <memory>
#include <mutex>
#include <optional>
#include <sstream>
#include <string>
#include <thread>
#include <vector>
#include <winrt/Windows.Data.Json.h>
#include <winrt/Windows.Foundation.Collections.h>
namespace Gdiplus { using std::max; using std::min; }
#include <gdiplus.h>

namespace fs = std::filesystem;
using winrt::Windows::Data::Json::JsonObject;
using winrt::Windows::Data::Json::JsonValueType;

namespace {

constexpr UINT WM_ICON = WM_APP + 1;     // the notification area talks to us
constexpr UINT WM_STATE = WM_APP + 2;    // lParam: State*, owned by the receiver
constexpr UINT WM_FAILED = WM_APP + 3;   // lParam: std::wstring*, owned by the receiver
constexpr UINT WM_LOGIN = WM_APP + 4;    // lParam: std::wstring*, the login mode
constexpr UINT WM_AGAIN = WM_APP + 5;    // the application was opened a second time

// tools/windows_app_smoke.py sends these; keep the numbers.
enum Command : UINT {
    OPEN = 100, PAUSE_ALL, RESUME_ALL, START, STOP, QUIT, PATH_ENTRY,
    LOGIN_OFF = 120, LOGIN_BACKGROUND, LOGIN_DESKTOP,
    FOLDERS = 1000, PER_FOLDER = 4       // FOLDERS + 4 * index + one of the actions below
};
enum FolderAction : UINT { FOLDER_SYNC, FOLDER_PAUSE, FOLDER_RESUME, FOLDER_SHOW };

enum class Tone { Off, Good, Busy, Bad };

struct Folder {
    std::wstring root, name, state, detail;
    Tone tone = Tone::Off;
    bool paused = false, open = true;
};

struct State {
    bool running = false, opening = false;
    std::vector<Folder> folders;
    std::vector<std::wstring> notices;
    std::wstring summary = L"Stopped";
    Tone tone = Tone::Off;
};

fs::path config, cli;
HWND window = nullptr;
State state;
std::wstring loginMode;                  // empty while unknown or unavailable
std::atomic<int> working{0};             // commands sent to the daemon and not answered yet
std::atomic<bool> leaving{false};
std::atomic<bool> stopping{false};
std::mutex turn;                         // a start waits for the stop before it, and the other way round
bool welcome = false;                    // opened by a person: a first start must not look like nothing happened
UINT taskbarCreated = 0;
HANDLE wake = nullptr;                   // set when the state is worth reading again at once

// --- text ---------------------------------------------------------------------------------------------------

std::wstring wide(const std::string& s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0);
    std::wstring out(n, L'\0');
    MultiByteToWideChar(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), n);
    return out;
}

std::string utf8(const std::wstring& s) {
    int n = WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), nullptr, 0, nullptr, nullptr);
    std::string out(n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, s.data(), static_cast<int>(s.size()), out.data(), n, nullptr, nullptr);
    return out;
}

std::wstring trimmed(std::wstring s) {
    const wchar_t* space = L" \t\r\n";
    s.erase(s.find_last_not_of(space) + 1);
    s.erase(0, s.find_first_not_of(space));
    return s;
}

/** A menu reads '&' as a shortcut mark, and a very long name would make the menu as wide as the screen. */
std::wstring label(std::wstring s, size_t most = 70) {
    if (s.size() > most) s = s.substr(0, most - 1) + L"…";
    for (size_t i = 0; (i = s.find(L'&', i)) != std::wstring::npos; i += 2) s.insert(i, 1, L'&');
    return s;
}

std::optional<std::wstring> environment(const wchar_t* name) {
    DWORD n = GetEnvironmentVariableW(name, nullptr, 0);
    if (n < 2) return std::nullopt;
    std::wstring value(n, L'\0');
    value.resize(GetEnvironmentVariableW(name, value.data(), n));
    return value;
}

// --- the daemon ---------------------------------------------------------------------------------------------

/**
 * One request on the control socket, one reply: lines, the first of which starts with OK or ERROR.
 * Nothing means that no daemon answers there. A sync answers when it is over, so it gets no time limit.
 */
std::optional<std::vector<std::string>> call(const std::string& request, DWORD limitMillis) {
    sockaddr_un address{};
    address.sun_family = AF_UNIX;
    std::string path = utf8((config / L"daemon.sock").wstring());
    if (path.size() >= sizeof(address.sun_path)) return std::nullopt;
    memcpy(address.sun_path, path.c_str(), path.size() + 1);
    SOCKET s = socket(AF_UNIX, SOCK_STREAM, 0);
    if (s == INVALID_SOCKET) return std::nullopt;
    setsockopt(s, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&limitMillis), sizeof limitMillis);
    std::string reply, line = request + "\n";
    bool ok = connect(s, reinterpret_cast<sockaddr*>(&address), sizeof address) == 0
        && send(s, line.data(), static_cast<int>(line.size()), 0) == static_cast<int>(line.size());
    char buffer[8192];
    int n = 0;
    // The empty line is the end. Windows can report the closed connection much later, or never.
    while (ok && reply.find("\n\n") == std::string::npos && (n = recv(s, buffer, sizeof buffer, 0)) > 0) reply.append(buffer, n);
    closesocket(s);
    if (!ok || reply.find("\n\n") == std::string::npos) return std::nullopt;
    std::vector<std::string> lines;
    std::istringstream in(reply);
    while (std::getline(in, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        if (line.empty()) break;
        lines.push_back(line);
    }
    if (lines.empty()) return std::nullopt;
    return lines;
}

bool answers() {
    auto reply = call("ping", 5000);
    return reply && reply->front().rfind("OK", 0) == 0;
}

/**
 * After a stop the daemon no longer answers, but it keeps its socket and its pid file while it closes its
 * folders, and a new daemon refuses to start until then. This waits for that to be over.
 */
void awaitClosed() {
    for (int i = 0; i < 600 && GetFileAttributesW((config / L"daemon.sock").c_str()) != INVALID_FILE_ATTRIBUTES; i++) {
        DWORD pid = 0;
        std::ifstream(config / L"daemon.pid") >> pid;
        HANDLE process = pid ? OpenProcess(SYNCHRONIZE, FALSE, pid) : nullptr;
        if (!process) return;
        DWORD ended = WaitForSingleObject(process, 100);
        CloseHandle(process);
        if (ended == WAIT_OBJECT_0) return;
    }
}

std::wstring text(const JsonObject& o, const wchar_t* key) {
    if (!o.HasKey(key) || o.GetNamedValue(key).ValueType() != JsonValueType::String) return L"";
    return std::wstring(o.GetNamedString(key));
}

double number(const JsonObject& o, const wchar_t* key) {
    if (!o.HasKey(key) || o.GetNamedValue(key).ValueType() != JsonValueType::Number) return 0;
    return o.GetNamedNumber(key);
}

std::wstring nameOf(const std::wstring& root) {
    std::wstring name = fs::path(root).filename().wstring();
    return name.empty() ? root : name;
}

/** The words of the web page, so that both say the same thing about the same folder. */
Folder describe(const JsonObject& o) {
    Folder f;
    f.root = text(o, L"root");
    f.name = nameOf(f.root);
    f.paused = o.GetNamedBoolean(L"paused", false);
    f.detail = text(o, L"remoteError");
    double pending = number(o, L"pendingSignals") + number(o, L"unstable");
    if (o.HasKey(L"backend") && o.GetNamedValue(L"backend").ValueType() == JsonValueType::Object)
        pending += number(o.GetNamedObject(L"backend"), L"pending");
    auto say = [&](Tone tone, const wchar_t* words) { f.tone = tone; f.state = words; };
    if (number(o, L"conflicts") > 0) say(Tone::Bad, L"Needs a choice");
    else if (!f.detail.empty() && number(o, L"remoteFailures") == 0) say(Tone::Bad, L"Needs its new passphrase");
    else if (!f.detail.empty() || number(o, L"remoteFailures") > 0) say(Tone::Bad, L"Can't reach the copy");
    else if (f.paused) say(Tone::Off, L"Paused");
    else if (pending > 0) say(Tone::Busy, L"Syncing…");
    else if (number(o, L"polls") == 0) say(Tone::Busy, L"Starting…");
    else say(Tone::Good, L"Up to date");
    return f;
}

State read() {
    State next;
    auto reply = call("status-json", 10000);
    if (!reply) return next;
    next.running = true;
    try {
        if (reply->size() < 2 || reply->front().rfind("OK", 0) != 0) throw winrt::hresult_error(E_FAIL);
        JsonObject all = JsonObject::Parse(wide((*reply)[1]));
        for (auto const& value : all.GetNamedArray(L"roots")) next.folders.push_back(describe(value.GetObject()));
        if (all.HasKey(L"unopened")) {
            for (auto const& value : all.GetNamedArray(L"unopened")) {
                Folder f;
                f.root = text(value.GetObject(), L"root");
                f.name = nameOf(f.root);
                f.detail = text(value.GetObject(), L"reason");
                f.state = L"Can't open";
                f.tone = Tone::Bad;
                f.open = false;
                next.folders.push_back(f);
            }
        }
        if (all.HasKey(L"notices")) {
            for (auto const& value : all.GetNamedArray(L"notices")) next.notices.emplace_back(value.GetString().c_str());
        }
        next.opening = number(all, L"opening") > 0;
    } catch (winrt::hresult_error const&) {
        next.folders.clear();
        next.summary = L"syncr gave an unexpected answer";
        next.tone = Tone::Bad;
        return next;
    }
    std::sort(next.folders.begin(), next.folders.end(), [](const Folder& a, const Folder& b) {
        return CompareStringOrdinal(a.name.c_str(), -1, b.name.c_str(), -1, TRUE) == CSTR_LESS_THAN;
    });
    // The worst state is the one shown: a folder in trouble never hides behind the ones that are fine.
    auto count = [&](Tone tone) { return std::count_if(next.folders.begin(), next.folders.end(), [&](const Folder& f) { return f.tone == tone; }); };
    auto bad = count(Tone::Bad);
    if (bad) next.summary = bad == 1 ? L"1 folder needs you" : std::to_wstring(bad) + L" folders need you";
    else if (next.opening) next.summary = L"Opening your folders…";
    else if (next.folders.empty()) next.summary = L"No folder yet";
    else if (count(Tone::Busy)) next.summary = L"Syncing…";
    else if (count(Tone::Good)) next.summary = L"Up to date";
    else next.summary = L"Paused";
    next.tone = bad ? Tone::Bad : next.opening || count(Tone::Busy) ? Tone::Busy : count(Tone::Good) ? Tone::Good : Tone::Off;
    return next;
}

// --- syncr.exe ----------------------------------------------------------------------------------------------

/** Quotes one argument the way the C runtime, and so the native image, splits it again. */
std::wstring quoted(const std::wstring& argument) {
    std::wstring out = L"\"";
    size_t slashes = 0;
    for (wchar_t c : argument) {
        if (c == L'\\') { slashes++; continue; }
        out.append(c == L'"' ? slashes * 2 + 1 : slashes, L'\\');
        slashes = 0;
        out += c;
    }
    return out.append(slashes * 2, L'\\') + L"\"";
}

HANDLE writable(const fs::path& file, DWORD disposition, DWORD access) {
    SECURITY_ATTRIBUTES inherit{sizeof inherit, nullptr, TRUE};
    return CreateFileW(file.c_str(), access, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, &inherit, disposition, FILE_ATTRIBUTE_NORMAL, nullptr);
}

/** Runs syncr without a console window and waits for it. Its output goes to `output`. */
DWORD launch(const std::vector<std::wstring>& arguments, HANDLE output) {
    std::wstring line = quoted(cli.wstring());
    for (auto const& a : arguments) line += L" " + quoted(a);
    SECURITY_ATTRIBUTES inherit{sizeof inherit, nullptr, TRUE};
    HANDLE nothing = CreateFileW(L"NUL", GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE, &inherit, OPEN_EXISTING, 0, nullptr);
    STARTUPINFOW startup{};
    startup.cb = sizeof startup;
    startup.dwFlags = STARTF_USESTDHANDLES;
    startup.hStdInput = nothing;
    startup.hStdOutput = startup.hStdError = output;
    PROCESS_INFORMATION process{};
    BOOL started = CreateProcessW(cli.c_str(), line.data(), nullptr, nullptr, TRUE, CREATE_NO_WINDOW, nullptr, config.c_str(), &startup, &process);
    DWORD code = started ? 0 : GetLastError();
    CloseHandle(nothing);
    if (!started) return code ? code : 1;
    WaitForSingleObject(process.hProcess, INFINITE);
    GetExitCodeProcess(process.hProcess, &code);
    CloseHandle(process.hThread);
    CloseHandle(process.hProcess);
    return code;
}

/**
 * Runs one command and returns what it printed. Through a file and not a pipe: the daemon that
 * `daemon start` leaves behind can inherit the handle, and reading a pipe to its end would then wait for
 * as long as the daemon lives.
 */
std::pair<DWORD, std::wstring> run(const std::vector<std::wstring>& arguments) {
    wchar_t directory[MAX_PATH + 1], file[MAX_PATH + 1];
    GetTempPathW(MAX_PATH, directory);
    if (!GetTempFileNameW(directory, L"syn", 0, file)) return {1, L"Windows gave no temporary file."};
    HANDLE output = writable(file, CREATE_ALWAYS, GENERIC_WRITE);
    if (output == INVALID_HANDLE_VALUE) return {1, L"Windows gave no temporary file."};
    DWORD code = launch(arguments, output);
    CloseHandle(output);
    std::ifstream in(fs::path(file), std::ios::binary);
    std::string printed((std::istreambuf_iterator<char>(in)), std::istreambuf_iterator<char>());
    in.close();
    DeleteFileW(file);
    return {code, trimmed(wide(printed))};
}

void post(UINT message, std::wstring words) {
    auto* p = new std::wstring(std::move(words));
    if (!PostMessageW(window, message, 0, reinterpret_cast<LPARAM>(p))) delete p;
}

/** Everything that waits for something runs off the window's thread, and the state is read again after it. */
template <class F> void later(F work) {
    working++;
    std::thread([work] {
        try { work(); }
        catch (std::exception const& e) { post(WM_FAILED, wide(e.what())); }
        working--;
        SetEvent(wake);
    }).detach();
}

void ask(std::string verb, std::wstring root = L"") {
    later([=] {
        auto reply = call(root.empty() ? verb : verb + " " + utf8(root), 0);
        if (!reply) { post(WM_FAILED, L"syncr did not answer."); return; }
        if (reply->front().rfind("ERROR", 0) == 0) { post(WM_FAILED, wide(reply->front().substr(std::min<size_t>(6, reply->front().size())))); return; }
        if (verb == "sync-json") {
            try {
                if (reply->size() == 2 && reply->front() == "OK") {
                    auto result = JsonObject::Parse(wide(reply->at(1)));
                    if (number(result, L"schema") == 1) {
                        if (!result.GetNamedBoolean(L"ok")) post(WM_FAILED, text(result, L"error"));
                        return;
                    }
                }
            } catch (winrt::hresult_error const&) {}
            post(WM_FAILED, L"Unknown sync outcome. Check status before trying again.");
        }
    });
}

/** Starts the daemon unless one answers already. Says why when it cannot. */
bool startDaemon() {
    std::lock_guard<std::mutex> one(turn);
    if (answers()) return true;
    awaitClosed();
    if (!fs::exists(cli)) { post(WM_FAILED, L"syncr.exe is missing. Keep it in the same folder as SyncrTray.exe."); return false; }
    auto [code, said] = run({L"daemon", L"start"});
    if (code) post(WM_FAILED, said.empty() ? L"syncr could not start." : said);
    return code == 0;
}

void stopDaemon() {
    later([] {
        std::lock_guard<std::mutex> one(turn);
        auto reply = call("stop", 0);
        if (!reply || reply->front().rfind("OK", 0) != 0) { post(WM_FAILED, L"syncr did not answer."); return; }
        stopping = true;
        awaitClosed();
        stopping = false;
    });
}

/** Let the CLI obtain a one-use link and open it without writing it to stdout or a file. */
void openPage(std::wstring page = L"") {
    later([page] {
        if (!startDaemon()) return;
        std::vector<std::wstring> args{L"ui", L"--open"};
        if (!page.empty()) args.insert(args.end(), {L"--page", page});
        auto [code, said] = run(args);
        if (code) post(WM_FAILED, said.empty() ? L"Could not open the syncr page." : said);
    });
}

void readLogin(std::wstring mode = L"") {
    later([=] {
        std::vector<std::wstring> arguments{L"daemon", L"login"};
        if (!mode.empty()) arguments.push_back(mode);
        auto [code, said] = run(arguments);
        if (code && !mode.empty()) post(WM_FAILED, said);
        auto cut = said.find_last_of(L'\n');
        post(WM_LOGIN, code ? L"" : trimmed(cut == std::wstring::npos ? said : said.substr(cut + 1)));
    });
}

// --- the syncr command in a terminal ------------------------------------------------------------------------

struct UserPath { std::wstring value; DWORD type = REG_EXPAND_SZ; bool readable = true; };

UserPath userPath() {
    UserPath path;
    DWORD bytes = 0;
    LSTATUS status = RegGetValueW(HKEY_CURRENT_USER, L"Environment", L"Path", RRF_RT_REG_SZ | RRF_RT_REG_EXPAND_SZ | RRF_NOEXPAND, &path.type, nullptr, &bytes);
    if (status == ERROR_FILE_NOT_FOUND) { path.type = REG_EXPAND_SZ; return path; }
    path.value.resize(bytes / sizeof(wchar_t) + 1);
    bytes = static_cast<DWORD>(path.value.size() * sizeof(wchar_t));
    if (status == ERROR_SUCCESS) status = RegGetValueW(HKEY_CURRENT_USER, L"Environment", L"Path", RRF_RT_REG_SZ | RRF_RT_REG_EXPAND_SZ | RRF_NOEXPAND, &path.type, path.value.data(), &bytes);
    path.readable = status == ERROR_SUCCESS;
    path.value.resize(path.readable ? wcslen(path.value.c_str()) : 0);
    return path;
}

std::vector<std::wstring> split(const std::wstring& path) {
    std::vector<std::wstring> parts;
    std::wistringstream in(path);
    for (std::wstring part; std::getline(in, part, L';');) if (!part.empty()) parts.push_back(part);
    return parts;
}

bool here(std::wstring entry) {
    wchar_t expanded[32768];
    if (ExpandEnvironmentStringsW(entry.c_str(), expanded, 32768)) entry = expanded;
    entry.erase(std::remove(entry.begin(), entry.end(), L'"'), entry.end());
    while (entry.size() > 3 && entry.back() == L'\\') entry.pop_back();
    return CompareStringOrdinal(entry.c_str(), -1, cli.parent_path().c_str(), -1, TRUE) == CSTR_EQUAL;
}

bool onPath() {
    auto parts = split(userPath().value);
    return std::any_of(parts.begin(), parts.end(), here);
}

/** Adds this folder to the user's PATH, or takes it out. Every other entry stays exactly as it was. */
void togglePath() {
    UserPath path = userPath();
    std::wstring directory = cli.parent_path().wstring();
    if (!path.readable || directory.find(L';') != std::wstring::npos) { post(WM_FAILED, L"The PATH of this account cannot be changed from here."); return; }
    std::wstring next;
    if (onPath()) {
        for (auto const& part : split(path.value)) if (!here(part)) next += (next.empty() ? L"" : L";") + part;
    } else {
        next = path.value;
        if (!next.empty() && next.back() != L';') next += L';';
        next += directory;
    }
    LSTATUS status = RegSetKeyValueW(HKEY_CURRENT_USER, L"Environment", L"Path", path.type, next.c_str(), static_cast<DWORD>((next.size() + 1) * sizeof(wchar_t)));
    if (status != ERROR_SUCCESS) { post(WM_FAILED, L"Windows refused to change the PATH."); return; }
    std::thread([] { SendMessageTimeoutW(HWND_BROADCAST, WM_SETTINGCHANGE, 0, reinterpret_cast<LPARAM>(L"Environment"), SMTO_ABORTIFHUNG, 2000, nullptr); }).detach();
}

// --- the icon and its menu ----------------------------------------------------------------------------------

/** The same mark as SyncrTray.ico, in the colour of the state. */
HICON draw(Tone tone) {
    int side = GetSystemMetricsForDpi(SM_CXSMICON, GetDpiForWindow(window));
    Gdiplus::Bitmap bitmap(side, side, PixelFormat32bppARGB);
    Gdiplus::Graphics g(&bitmap);
    g.SetSmoothingMode(Gdiplus::SmoothingModeAntiAlias);
    g.ScaleTransform(side / 32.0f, side / 32.0f);
    Gdiplus::Color colour = tone == Tone::Good ? Gdiplus::Color(0x16, 0x95, 0x6B) : tone == Tone::Busy ? Gdiplus::Color(0x36, 0x74, 0xDF)
        : tone == Tone::Bad ? Gdiplus::Color(0xD9, 0x77, 0x06) : Gdiplus::Color(0x80, 0x80, 0x80);
    Gdiplus::SolidBrush disc(colour), white(Gdiplus::Color(255, 255, 255));
    g.FillEllipse(&disc, 0.0f, 0.0f, 31.5f, 31.5f);
    Gdiplus::Pen pen(Gdiplus::Color(255, 255, 255), 3.2f);
    g.DrawArc(&pen, 7.0f, 7.0f, 18.0f, 18.0f, 200.0f, 130.0f);
    g.DrawArc(&pen, 7.0f, 7.0f, 18.0f, 18.0f, 20.0f, 130.0f);
    Gdiplus::PointF one[] = {{27.5f, 7.0f}, {26.5f, 16.0f}, {19.0f, 11.5f}}, two[] = {{4.5f, 25.0f}, {5.5f, 16.0f}, {13.0f, 20.5f}};
    g.FillPolygon(&white, one, 3);
    g.FillPolygon(&white, two, 3);
    HICON icon = nullptr;
    bitmap.GetHICON(&icon);
    return icon;
}

NOTIFYICONDATAW icon() {
    NOTIFYICONDATAW data{};
    data.cbSize = sizeof data;
    data.hWnd = window;
    data.uID = 1;
    return data;
}

void show(DWORD message) {
    static HICON current = nullptr;
    HICON next = draw(state.tone);
    std::wstring words = L"Syncr · " + state.summary;
    auto data = icon();
    data.uFlags = NIF_ICON | NIF_TIP | NIF_MESSAGE | NIF_SHOWTIP;
    data.uCallbackMessage = WM_ICON;
    data.hIcon = next;
    wcsncpy_s(data.szTip, words.c_str(), _TRUNCATE);
    if (!Shell_NotifyIconW(message, &data) && message == NIM_MODIFY) Shell_NotifyIconW(NIM_ADD, &data);
    if (message == NIM_ADD) { data.uVersion = NOTIFYICON_VERSION_4; Shell_NotifyIconW(NIM_SETVERSION, &data); }
    if (current) DestroyIcon(current);
    current = next;
    SetWindowTextW(window, words.c_str()); // never on screen; it lets a test read what the icon says
}

void balloon(const std::wstring& title, const std::wstring& words, DWORD kind) {
    auto data = icon();
    data.uFlags = NIF_INFO;
    data.dwInfoFlags = kind | NIIF_RESPECT_QUIET_TIME;
    wcsncpy_s(data.szInfoTitle, title.c_str(), _TRUNCATE);
    wcsncpy_s(data.szInfo, words.c_str(), _TRUNCATE);
    Shell_NotifyIconW(NIM_MODIFY, &data);
}

void add(HMENU menu, UINT id, const std::wstring& words, UINT flags = 0) { AppendMenuW(menu, MF_STRING | flags, id, words.c_str()); }
void separator(HMENU menu) { AppendMenuW(menu, MF_SEPARATOR, 0, nullptr); }

void showMenu(POINT at) {
    const State now = state; // what the menu shows must be what its commands act on
    HMENU menu = CreatePopupMenu();
    add(menu, 0, label(working && now.running ? L"Working…" : now.summary), MF_GRAYED);
    separator(menu);
    for (size_t i = 0; i < now.folders.size() && i < 100; i++) {
        const Folder& f = now.folders[i];
        UINT first = static_cast<UINT>(FOLDERS + PER_FOLDER * i);
        HMENU sub = CreatePopupMenu();
        add(sub, 0, label(f.root), MF_GRAYED);
        if (!f.detail.empty()) add(sub, 0, label(f.detail), MF_GRAYED);
        separator(sub);
        if (f.open) {
            add(sub, first + FOLDER_SYNC, L"Sync now");
            add(sub, first + (f.paused ? FOLDER_RESUME : FOLDER_PAUSE), f.paused ? L"Resume" : L"Pause");
        }
        add(sub, first + FOLDER_SHOW, L"Open the folder");
        AppendMenuW(menu, MF_POPUP | MF_STRING, reinterpret_cast<UINT_PTR>(sub), (label(f.name, 40) + L" – " + f.state).c_str());
    }
    if (!now.folders.empty()) separator(menu);
    add(menu, OPEN, L"Open Syncr");
    SetMenuDefaultItem(menu, OPEN, FALSE);
    if (now.running && std::any_of(now.folders.begin(), now.folders.end(), [](const Folder& f) { return f.open; })) {
        bool allPaused = std::all_of(now.folders.begin(), now.folders.end(), [](const Folder& f) { return f.paused || !f.open; });
        add(menu, allPaused ? RESUME_ALL : PAUSE_ALL, allPaused ? L"Resume all" : L"Pause all");
    }
    separator(menu);
    HMENU login = CreatePopupMenu();
    auto mode = [&](UINT id, const wchar_t* words, const wchar_t* name) { add(login, id, words, loginMode == name ? MF_CHECKED : 0); };
    mode(LOGIN_OFF, L"No", L"off");
    mode(LOGIN_BACKGROUND, L"In the background", L"background");
    mode(LOGIN_DESKTOP, L"With an icon", L"desktop");
    AppendMenuW(menu, MF_POPUP | MF_STRING | (loginMode.empty() ? MF_GRAYED : 0), reinterpret_cast<UINT_PTR>(login), L"Start when I sign in");
    add(menu, PATH_ENTRY, L"Use the syncr command in a terminal", onPath() ? MF_CHECKED : 0);
    separator(menu);
    if (now.running) add(menu, STOP, L"Stop syncr"); else add(menu, START, L"Start syncr", working ? MF_GRAYED : 0);
    add(menu, QUIT, L"Quit the icon");
    // Without the foreground, a menu of the notification area does not close when clicking elsewhere.
    SetForegroundWindow(window);
    UINT chosen = TrackPopupMenuEx(menu, TPM_RETURNCMD | TPM_NONOTIFY | TPM_RIGHTBUTTON | (GetSystemMetrics(SM_MENUDROPALIGNMENT) ? TPM_RIGHTALIGN : 0), at.x, at.y, window, nullptr);
    PostMessageW(window, WM_NULL, 0, 0);
    DestroyMenu(menu);
    if (chosen >= FOLDERS) {
        const Folder& f = now.folders[(chosen - FOLDERS) / PER_FOLDER];
        switch ((chosen - FOLDERS) % PER_FOLDER) {
            case FOLDER_SYNC: ask("sync-json", f.root); break;
            case FOLDER_PAUSE: ask("pause", f.root); break;
            case FOLDER_RESUME: ask("resume", f.root); break;
            // "explore" opens a folder and nothing else: a path that became a program is not run.
            case FOLDER_SHOW: if (fs::is_directory(f.root)) ShellExecuteW(nullptr, L"explore", f.root.c_str(), nullptr, nullptr, SW_SHOWNORMAL); break;
        }
    } else if (chosen) SendMessageW(window, WM_COMMAND, chosen, 0);
}

void command(UINT id) {
    switch (id) {
        case OPEN: openPage(); break;
        case PAUSE_ALL: ask("pause"); break;
        case RESUME_ALL: ask("resume"); break;
        case START: later([] { startDaemon(); }); break;
        case STOP: stopDaemon(); break;
        case PATH_ENTRY: togglePath(); break;
        case LOGIN_OFF: readLogin(L"off"); break;
        case LOGIN_BACKGROUND: readLogin(L"background"); break;
        case LOGIN_DESKTOP: readLogin(L"desktop"); break;
        case QUIT: DestroyWindow(window); break;
    }
}

std::wstring notificationPage;
std::vector<std::wstring> activeNotices;
void updateNotices(const State& now) {
    if (!now.running || now.opening) return;
    bool restored = false, attention = false;
    for (auto const& key : now.notices) {
        if (std::find(activeNotices.begin(), activeNotices.end(), key) != activeNotices.end()) continue;
        if (key.rfind(L"restored-", 0) == 0) restored = true;
        else attention = true;
    }
    activeNotices = now.notices;
    if (!attention && !restored) return;
    notificationPage = attention ? L"needs" : L"log";
    balloon(L"Syncr", attention ? L"Sync needs attention. Open Needs you to review." : L"Restore complete. Open Log for details.", NIIF_INFO);
}

LRESULT CALLBACK handle(HWND w, UINT message, WPARAM wParam, LPARAM lParam) {
    if (message == taskbarCreated && taskbarCreated) { show(NIM_ADD); return 0; } // Explorer restarted
    switch (message) {
        case WM_ICON:
            if (LOWORD(lParam) == WM_CONTEXTMENU) showMenu({GET_X_LPARAM(wParam), GET_Y_LPARAM(wParam)});
            else if (LOWORD(lParam) == NIN_BALLOONUSERCLICK) openPage(notificationPage);
            else if (LOWORD(lParam) == NIN_SELECT || LOWORD(lParam) == NIN_KEYSELECT) openPage();
            return 0;
        case WM_STATE: {
            std::unique_ptr<State> next(reinterpret_cast<State*>(lParam));
            state = std::move(*next);
            show(NIM_MODIFY);
            updateNotices(state);
            if (welcome && state.running && !state.opening) {
                welcome = false;
                if (state.folders.empty()) openPage(); // nothing to sync yet, so the page is what comes next
                else if (state.notices.empty()) balloon(L"Syncr is on", L"It lives here, near the clock. Click the icon to open it.", NIIF_INFO);
            }
            return 0;
        }
        case WM_FAILED: {
            std::unique_ptr<std::wstring> words(reinterpret_cast<std::wstring*>(lParam));
            notificationPage.clear();
            balloon(L"Syncr", *words, NIIF_WARNING);
            return 0;
        }
        case WM_LOGIN: {
            std::unique_ptr<std::wstring> mode(reinterpret_cast<std::wstring*>(lParam));
            loginMode = *mode;
            return 0;
        }
        case WM_AGAIN: openPage(); return 0;
        case WM_COMMAND: command(LOWORD(wParam)); return 0;
        case WM_DPICHANGED: show(NIM_MODIFY); return 0;
        case WM_DESTROY: {
            auto data = icon();
            Shell_NotifyIconW(NIM_DELETE, &data);
            PostQuitMessage(0);
            return 0;
        }
    }
    return DefWindowProcW(w, message, wParam, lParam);
}

/** One icon per configuration directory; two test profiles must not take each other for the same one. */
std::wstring identity() {
    std::wstring key = config.wstring();
    CharLowerBuffW(key.data(), static_cast<DWORD>(key.size()));
    unsigned long long hash = 1469598103934665603ull;
    for (wchar_t c : key) hash = (hash ^ c) * 1099511628211ull;
    return L"SyncrTray-" + std::to_wstring(hash);
}

int background() {
    if (answers()) return 0;
    awaitClosed();
    HANDLE log = writable(config / L"daemon.log", OPEN_ALWAYS, FILE_APPEND_DATA | SYNCHRONIZE);
    if (log == INVALID_HANDLE_VALUE) return 1;
    // The exit code goes back to the login task, which starts the daemon again after a crash and not after a stop.
    return static_cast<int>(launch({L"daemon", L"run", L"--no-prompt"}, log));
}

int icons(HINSTANCE instance, bool atLogin) {
    std::wstring name = identity();
    HANDLE only = CreateMutexW(nullptr, FALSE, (L"Local\\" + name).c_str());
    if (!only || GetLastError() == ERROR_ALREADY_EXISTS) {
        HWND first = FindWindowW(name.c_str(), nullptr);
        if (first && !atLogin) {
            DWORD owner = 0;
            GetWindowThreadProcessId(first, &owner);
            AllowSetForegroundWindow(owner); // or the browser it opens stays behind the other windows
            PostMessageW(first, WM_AGAIN, 0, 0);
        }
        return 0;
    }
    welcome = !atLogin;
    ULONG_PTR graphics = 0;
    Gdiplus::GdiplusStartupInput input;
    Gdiplus::GdiplusStartup(&graphics, &input, nullptr);
    WNDCLASSW type{};
    type.lpfnWndProc = handle;
    type.hInstance = instance;
    type.lpszClassName = name.c_str();
    RegisterClassW(&type);
    taskbarCreated = RegisterWindowMessageW(L"TaskbarCreated");
    // A hidden top-level window and not a message-only one, which would never hear that Explorer restarted.
    window = CreateWindowExW(WS_EX_TOOLWINDOW, name.c_str(), L"Syncr", WS_POPUP, 0, 0, 0, 0, nullptr, nullptr, instance, nullptr);
    if (!window) return 1;
    state.summary = L"Starting…";
    show(NIM_ADD);
    wake = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    later([] { startDaemon(); });
    readLogin();
    std::thread watcher([] {
        winrt::init_apartment();
        while (!leaving) {
            auto* next = new State(read());
            if (!next->running && working) { next->summary = stopping ? L"Stopping…" : L"Starting…"; next->tone = Tone::Busy; }
            if (!PostMessageW(window, WM_STATE, 0, reinterpret_cast<LPARAM>(next))) delete next;
            WaitForSingleObject(wake, 3000);
        }
    });
    MSG message;
    while (GetMessageW(&message, nullptr, 0, 0) > 0) DispatchMessageW(&message);
    leaving = true;
    SetEvent(wake);
    watcher.join();
    // Threads still waiting for the daemon end with the process. The daemon itself goes on.
    ExitProcess(0);
}

} // namespace

int WINAPI wWinMain(HINSTANCE instance, HINSTANCE, PWSTR, int) {
    wchar_t self[32768];
    GetModuleFileNameW(nullptr, self, 32768);
    cli = fs::path(self).parent_path() / L"syncr.exe";
    bool atLogin = false, hidden = false;
    int count = 0;
    LPWSTR* arguments = CommandLineToArgvW(GetCommandLineW(), &count);
    for (int i = 1; i < count; i++) {
        std::wstring a = arguments[i];
        if (a == L"--login") atLogin = true;
        else if (a == L"--background") hidden = true;
        else if (a == L"--config" && i + 1 < count) config = arguments[++i];
    }
    LocalFree(arguments);
    // The order the daemon itself uses.
    if (config.empty()) {
        if (auto own = environment(L"SYNCR_CONFIG")) config = *own;
        else if (auto xdg = environment(L"XDG_CONFIG_HOME")) config = fs::path(*xdg) / L"syncr";
        else if (auto data = environment(L"APPDATA")) config = fs::path(*data) / L"syncr";
        else return 1;
    }
    std::error_code failed;
    config = fs::absolute(config, failed).lexically_normal();
    fs::create_directories(config, failed);
    if (failed) {
        MessageBoxW(nullptr, (L"Syncr cannot use its folder:\n" + config.wstring()).c_str(), L"Syncr", MB_ICONERROR);
        return 1;
    }
    SetEnvironmentVariableW(L"SYNCR_CONFIG", config.c_str());
    WSADATA sockets;
    WSAStartup(MAKEWORD(2, 2), &sockets);
    return hidden ? background() : icons(instance, atLogin);
}
