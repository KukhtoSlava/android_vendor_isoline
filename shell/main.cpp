// Isoline shell service. Protocol on /dev/socket/isoline_shell, little endian:
//   request:  u32 timeout_ms, u32 length, command (UTF-8, run by /system/bin/sh -c)
//   response: i32 status, u8 cut, u32 length, output (stdout and stderr together)
// status is the exit code, 128 + signal, or one of the negative values below.

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <string>
#include <thread>

#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <cutils/sockets.h>

using android::base::unique_fd;

namespace {

constexpr const char* kBridge = "org.isoline.bridge";
constexpr uint32_t kMaxCommand = 64 * 1024;
constexpr size_t kMaxOutput = 256 * 1024;
constexpr uint32_t kMaxTimeoutMs = 10 * 60 * 1000;
constexpr int kMaxClients = 4;

constexpr int32_t kNotRun = -1;
constexpr int32_t kTimedOut = -2;
constexpr int32_t kRefused = -3;

std::atomic<int> clients{0};
int64_t nowMs() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000LL + ts.tv_nsec / 1000000;
}

// The bridge's uid as the package manager has it now, looked up for every caller.
uid_t lookUpBridgeUid() {
    FILE* p = popen("/system/bin/cmd package list packages -U org.isoline.bridge", "r");
    if (!p) return 0;
    char line[512];
    uid_t found = 0;
    std::string want = std::string("package:") + kBridge + " ";
    while (fgets(line, sizeof line, p)) {
        if (strncmp(line, want.c_str(), want.size()) != 0) continue;
        const char* u = strstr(line, "uid:");
        if (u) found = static_cast<uid_t>(strtoul(u + 4, nullptr, 10));
    }
    pclose(p);
    return found;
}

bool isBridge(uid_t uid) {
    uid_t bridge = lookUpBridgeUid();
    return bridge != 0 && uid == bridge;
}

bool readAll(int fd, void* buf, size_t n) {
    auto* p = static_cast<uint8_t*>(buf);
    while (n > 0) {
        ssize_t r = TEMP_FAILURE_RETRY(read(fd, p, n));
        if (r <= 0) return false;
        p += r;
        n -= r;
    }
    return true;
}

bool writeAll(int fd, const void* buf, size_t n) {
    auto* p = static_cast<const uint8_t*>(buf);
    while (n > 0) {
        ssize_t w = TEMP_FAILURE_RETRY(send(fd, p, n, MSG_NOSIGNAL));
        if (w <= 0) return false;
        p += w;
        n -= w;
    }
    return true;
}

void reply(int fd, int32_t status, bool cut, const std::string& out) {
    uint8_t flag = cut ? 1 : 0;
    uint32_t len = out.size();
    if (writeAll(fd, &status, sizeof status) && writeAll(fd, &flag, 1) && writeAll(fd, &len, sizeof len)) {
        writeAll(fd, out.data(), out.size());
    }
}

int32_t run(const std::string& command, uint32_t timeoutMs, std::string* out, bool* cut) {
    int pipeFds[2];
    if (pipe2(pipeFds, O_CLOEXEC) != 0) return kNotRun;
    unique_fd readEnd(pipeFds[0]), writeEnd(pipeFds[1]);
    pid_t pid = fork();
    if (pid < 0) return kNotRun;
    if (pid == 0) {
        setpgid(0, 0);
        int devnull = open("/dev/null", O_RDONLY);
        dup2(devnull, STDIN_FILENO);
        dup2(writeEnd.get(), STDOUT_FILENO);
        dup2(writeEnd.get(), STDERR_FILENO);
        if (chdir("/data/local/tmp") != 0) chdir("/");
        signal(SIGPIPE, SIG_DFL);
        execl("/system/bin/sh", "sh", "-c", command.c_str(), static_cast<char*>(nullptr));
        _exit(127);
    }
    setpgid(pid, pid);
    writeEnd.reset();
    int64_t deadline = nowMs() + timeoutMs;
    bool timedOut = false;
    bool open = true;
    int status = 0;
    bool exited = false;
    char buf[16 * 1024];
    while (!exited) {
        int64_t left = deadline - nowMs();
        if (left <= 0) {
            timedOut = true;
            break;
        }
        if (open) {
            pollfd pfd = {readEnd.get(), POLLIN, 0};
            int r = TEMP_FAILURE_RETRY(poll(&pfd, 1, static_cast<int>(std::min<int64_t>(left, 100))));
            if (r > 0) {
                ssize_t n = TEMP_FAILURE_RETRY(read(readEnd.get(), buf, sizeof buf));
                if (n <= 0) {
                    open = false;
                } else {
                    size_t room = kMaxOutput - std::min(out->size(), kMaxOutput);
                    out->append(buf, std::min(static_cast<size_t>(n), room));
                    if (static_cast<size_t>(n) > room) *cut = true;
                }
            } else if (r < 0) {
                open = false;
            }
        } else {
            usleep(50 * 1000);
        }
        exited = TEMP_FAILURE_RETRY(waitpid(pid, &status, WNOHANG)) == pid;
    }
    // Background children the command left behind would keep the process group.
    kill(-pid, SIGKILL);
    if (!exited) TEMP_FAILURE_RETRY(waitpid(pid, &status, 0));
    if (open) {
        fcntl(readEnd.get(), F_SETFL, O_NONBLOCK);
        ssize_t n;
        while ((n = TEMP_FAILURE_RETRY(read(readEnd.get(), buf, sizeof buf))) > 0) {
            size_t room = kMaxOutput - std::min(out->size(), kMaxOutput);
            out->append(buf, std::min(static_cast<size_t>(n), room));
            if (static_cast<size_t>(n) > room) *cut = true;
        }
    }
    if (timedOut) return kTimedOut;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return kNotRun;
}

void serve(unique_fd fd) {
    ucred cred = {};
    socklen_t len = sizeof cred;
    if (getsockopt(fd.get(), SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0 || !isBridge(cred.uid)) {
        LOG(WARNING) << "refused uid " << cred.uid;
        reply(fd.get(), kRefused, false, "only the Isoline bridge may use this");
        return;
    }
    timeval tv = {5, 0};
    setsockopt(fd.get(), SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    uint32_t timeoutMs = 0, size = 0;
    if (!readAll(fd.get(), &timeoutMs, sizeof timeoutMs) || !readAll(fd.get(), &size, sizeof size) ||
        size == 0 || size > kMaxCommand) {
        return;
    }
    std::string command(size, '\0');
    if (!readAll(fd.get(), command.data(), size)) return;
    timeoutMs = std::min(std::max(timeoutMs, 1000u), kMaxTimeoutMs);
    std::string out;
    bool cut = false;
    int32_t status = run(command, timeoutMs, &out, &cut);
    LOG(INFO) << "ran for the bridge, status " << status;
    reply(fd.get(), status, cut, out);
}

}  // namespace

int main() {
    android::base::InitLogging(nullptr, android::base::LogdLogger(android::base::SYSTEM));
    signal(SIGPIPE, SIG_IGN);
    signal(SIGCHLD, SIG_DFL);
    int server = android_get_control_socket("isoline_shell");
    if (server < 0) LOG(FATAL) << "no isoline_shell socket from init";
    fcntl(server, F_SETFD, FD_CLOEXEC);
    if (listen(server, 8) != 0) PLOG(FATAL) << "listen";
    while (true) {
        int client = TEMP_FAILURE_RETRY(accept4(server, nullptr, nullptr, SOCK_CLOEXEC));
        if (client < 0) continue;
        if (clients.fetch_add(1) >= kMaxClients) {
            clients.fetch_sub(1);
            reply(client, kRefused, false, "too many commands at once; try again");
            close(client);
            continue;
        }
        std::thread([client] {
            serve(unique_fd(client));
            clients.fetch_sub(1);
        }).detach();
    }
}
