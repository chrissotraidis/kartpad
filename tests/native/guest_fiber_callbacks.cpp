// Exercise the runtime's real host stacks and register dispatch with synthetic guest threads.
#include "abi_bridge.h"
#include "fiber_manager.h"
#include "memory.h"

#include <cstdio>
#include <cstdlib>

namespace {
using Manager = Fiber::GuestFiberManager;
constexpr uint32_t mainThread = 0x80010000, worker = 0x80011000, fresh = 0x80012000;
constexpr uint32_t workerEntry = 0x80020000;
constexpr uint32_t mainRegister = 0xaaaa0029, callbackRegister = 0xcccc0029;
CpuContext* lastWorkerContext = nullptr;

void switchTo(uint32_t thread, CpuContext* cpu) {
    Memory::Write32(0x800000e4, thread);
    Memory::Write32(0x800000d4, thread);
    Manager::SwitchToThread(thread, cpu);
}

void runWorker(CpuContext* cpu) {
    for (;;) {
        lastWorkerContext = cpu;
        cpu->gpr[29] = 0xbbbb0029;
        switchTo(mainThread, cpu);
    }
}

void require(bool ok, const char* message) {
    if (!ok) {
        std::fprintf(stderr, "FAIL %s\n", message);
        std::exit(1);
    }
}
}

extern "C" int kartpad_fiber_test_main(int, char**) {
    Memory::Init(24 * 1024 * 1024);
    auto& file = GetPersistentCpuContext();
    CpuContextScope mainScope(&file);
    TranslatedFunctionInfo entry{};
    entry.address = workerEntry;
    entry.kind = FunctionKind::Native;
    entry.rawCpuInvoker = runWorker;
    TranslatedFunctionRegistry::Register(entry);
    Manager::Initialize();
    Manager::RegisterMainThreadAsFiber(mainThread, &file);
    Manager::CreateGuestFiber(worker, workerEntry, 0, 0x80100000);
    Manager::CreateGuestFiber(fresh, workerEntry, 0, 0x80200000);

    file.gpr[29] = mainRegister;
    switchTo(worker, &file);
    require(file.gpr[29] == mainRegister, "ordinary switch corrupted main registers");
    for (auto thread : {worker, fresh}) {
        CpuContext callback = file;
        callback.gpr[29] = callbackRegister;
        CpuContextScope callbackScope(&callback);
        switchTo(thread, &callback);
        require(lastWorkerContext == &file, "worker used callback stack storage");
        require(TryGetCpuContext() == &callback, "resumed with wrong active CPU context");
        require(callback.gpr[29] == callbackRegister, "callback registers changed");
        require(file.gpr[29] == mainRegister, "interrupted thread registers changed");
    }
    std::puts("PASS ordinary switch and callback switches to suspended and new threads");
    return 0;
}
