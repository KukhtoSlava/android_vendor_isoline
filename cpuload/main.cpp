/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Isoline CPU load service: hands the /proc/stat CPU counters to the monitor app,
// whose SELinux domain (platform_app) may not read /proc/stat.

#include <cstdint>
#include <fstream>
#include <sstream>
#include <string>

#include <aidl/org/isoline/cpuload/BnCpuLoad.h>
#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>

namespace {

using aidl::org::isoline::cpuload::BnCpuLoad;
using aidl::org::isoline::cpuload::CpuTimes;

constexpr char kServiceName[] = "isoline.cpuload";

// Parses the first ("cpu") line of /proc/stat:
//   cpu  user nice system idle iowait irq softirq steal guest guest_nice
// guest and guest_nice are already included in user and nice, so they are skipped.
bool ReadCpuTimes(CpuTimes* out) {
    std::ifstream stat("/proc/stat");
    std::string line;
    if (!std::getline(stat, line)) {
        PLOG(ERROR) << "read /proc/stat";
        return false;
    }
    std::istringstream fields(line);
    std::string label;
    fields >> label;
    if (label != "cpu") {
        LOG(ERROR) << "unexpected /proc/stat line: " << line;
        return false;
    }
    int64_t ticks[8] = {};
    for (int64_t& value : ticks) {
        if (!(fields >> value)) {
            LOG(ERROR) << "short /proc/stat line: " << line;
            return false;
        }
    }
    out->totalTicks = 0;
    for (int64_t value : ticks) out->totalTicks += value;
    out->idleTicks = ticks[3] + ticks[4];  // idle + iowait
    return true;
}

class CpuLoad : public BnCpuLoad {
  public:
    ndk::ScopedAStatus getCpuTimes(CpuTimes* out) override {
        if (!ReadCpuTimes(out)) {
            return ndk::ScopedAStatus::fromServiceSpecificErrorWithMessage(
                    1, "cannot read /proc/stat");
        }
        return ndk::ScopedAStatus::ok();
    }
};

}  // namespace

int main(int /*argc*/, char** argv) {
    android::base::InitLogging(argv, android::base::LogdLogger(android::base::SYSTEM));

    // One binder thread is enough: the calls are short and rare.
    ABinderProcess_setThreadPoolMaxThreadCount(0);
    auto service = ndk::SharedRefBase::make<CpuLoad>();
    // A lazy service: servicemanager starts it on demand (see the .rc file) and, once no
    // client holds a reference for a few seconds, lets it exit.
    const binder_status_t status =
            AServiceManager_registerLazyService(service->asBinder().get(), kServiceName);
    CHECK_EQ(status, STATUS_OK) << "registerLazyService " << kServiceName;
    LOG(INFO) << "registered " << kServiceName;

    ABinderProcess_joinThreadPool();
    return 1;  // joinThreadPool never returns
}
