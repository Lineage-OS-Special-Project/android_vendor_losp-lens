#pragma once

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <functional>
#include <mutex>
#include <thread>
#include <vector>

namespace gpcam {

// One set of worker threads for the whole process, shared by the merge, the looks and portrait. pfor
// used to start and join 8 new threads per call;
// the hundreds of short calls of a merge then ran on cold threads (scheduler placement, clock ramp-up):
// a 3 MP blur took 121 ms on the Pixel 10 Pro, a few ms of work (2026-12-15, tools/merge-bench).
class Pool {
public:
    Pool() {
        const int t = std::max(1u, std::thread::hardware_concurrency());
        for (int i = 1; i < t; i++) workers.emplace_back([this] { loop(); });
    }
    template <class F>
    void run(int n, F& f) {
        std::lock_guard<std::mutex> one(callLock);  // calls from several threads take turns
        if (n <= 0) return;
        {
            std::lock_guard<std::mutex> g(m);
            job = [&f](int k) { f(k); };
            total = n;
            next.store(0);
            active = (int)workers.size();
            gen++;
        }
        cv.notify_all();
        work();
        std::unique_lock<std::mutex> g(m);
        doneCv.wait(g, [this] { return active == 0; });
        job = nullptr;
    }

private:
    void work() {
        for (;;) {
            const int k = next.fetch_add(1);
            if (k >= total) break;
            job(k);
        }
    }
    void loop() {
        unsigned seen = 0;
        for (;;) {
            {
                std::unique_lock<std::mutex> g(m);
                cv.wait(g, [&] { return gen != seen; });
                seen = gen;
            }
            work();
            std::lock_guard<std::mutex> g(m);
            if (--active == 0) doneCv.notify_one();
        }
    }
    std::vector<std::thread> workers;
    std::mutex m, callLock;
    std::condition_variable cv, doneCv;
    std::function<void(int)> job;
    std::atomic<int> next{0};
    int total = 0, active = 0;
    unsigned gen = 0;
};

// Never destroyed: the workers live as long as the process. Inline, so every file shares this one.
inline Pool& pool() {
    static Pool* p = new Pool();
    return *p;
}

// f(0) .. f(n-1) on the pool's threads and the caller. Calls from several threads take turns; f must
// not call pfor itself (the pool is busy with the outer call).
template <class F>
void pfor(int n, F f) {
    pool().run(n, f);
}

}  // namespace gpcam
