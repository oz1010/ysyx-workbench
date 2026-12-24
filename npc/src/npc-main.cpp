#include <stdio.h>
#include <stdlib.h>
#include <assert.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <chrono>
#include <thread>
#include <vector>
#include <memory>
#include "memory/paddr.h"
#include "memory/vaddr.h"
#include "device/vdev.h"
#include "dm/dtm.h"
#include "utils.h"

namespace
{
struct ancestor_proc_t
{
    int pid;
    unsigned long long starttime;
};

bool read_proc_ancestor_stat(int pid, int *ppid, unsigned long long *starttime)
{
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/stat", pid);
    FILE *fp = fopen(path, "r");
    if (!fp)
        return false;
    char buf[512];
    char *line = fgets(buf, sizeof(buf), fp);
    fclose(fp);
    if (!line)
        return false;

    char *cur = strrchr(buf, ')');
    if (!cur)
        return false;
    cur++;

    char *saveptr = NULL;
    char *tok = strtok_r(cur, " ", &saveptr);
    int field_idx = 3;
    bool got_ppid = false;
    bool got_start = false;
    while (tok)
    {
        if (field_idx == 3 && (tok[0] == 'Z' || tok[0] == 'X'))
        {
            return false;
        }
        if (field_idx == 4)
        {
            *ppid = atoi(tok);
            got_ppid = true;
        }
        else if (field_idx == 22)
        {
            *starttime = strtoull(tok, NULL, 10);
            got_start = true;
            break;
        }
        field_idx++;
        tok = strtok_r(NULL, " ", &saveptr);
    }
    return got_ppid && got_start;
}

void launcher_watchdog_thread(std::vector<ancestor_proc_t> ancestors)
{
    while (true)
    {
        std::this_thread::sleep_for(std::chrono::milliseconds(200));
        for (const auto &a : ancestors)
        {
            int ppid = 0;
            unsigned long long starttime = 0;
            if (!read_proc_ancestor_stat(a.pid, &ppid, &starttime) ||
                starttime != a.starttime)
            {
                _exit(0);
            }
        }
    }
}

void start_launcher_watchdog()
{
    std::vector<ancestor_proc_t> ancestors;
    int pid = getppid();
    while (pid > 0 && ancestors.size() < 64)
    {
        int ppid = 0;
        unsigned long long starttime = 0;
        if (!read_proc_ancestor_stat(pid, &ppid, &starttime))
            break;
        ancestors.push_back({pid, starttime});
        if (pid == 1)
            break;
        pid = ppid;
    }
    if (!ancestors.empty())
    {
        std::thread(launcher_watchdog_thread, ancestors).detach();
    }
}
} // namespace

void init_monitor(int argc, char *argv[]);
void am_init_monitor();
void engine_start();
int is_exit_status_bad();
void exit_vsimu();

word_t *rv_get_gpr(CPU_state *c, size_t idx)
{
    assert(idx < DM_ARRAY_SIZE(c->gpr) && "get gpr is out of range");
    return &c->gpr[idx];
}

int rv_access_mem(uint32_t write, uint32_t pc, uint32_t size, uint8_t *data)
{
    assert(size <= 4 && "access memory size is greater than 4");
    vdev_item_t *mem_item = find_vdev_item(pc);

    if (mem_item && mem_item->handler)
    {
        // 内存区域
        mem_item->handler(mem_item, write, pc, size, (word_t *)data);
    }
    else
    {
        show_vdev();
        LOG_ERROR("%s memory is out of range, pc:%#x size:%u", write ? "write" : "read", pc, size);
        assert(0);
    }

    return 0;
}

int main(int argc, char **argv)
{
    start_launcher_watchdog();

    printf("Start NPC ...\n");

    /* Initialize the monitor. */
#ifdef CONFIG_TARGET_AM
    am_init_monitor();
#else
    init_monitor(argc, argv);
#endif

#if CONFIG_DEBUG_MODULE
    // 初始化调试模块
    extern CPU_state *cur_cpu;
    extern CPU_state cpu;
    cur_cpu = &cpu;
    cpu_opt_t rv_cpu_opt = {
        .get_gpr = rv_get_gpr,
        .access_mem = rv_access_mem,
    };
    dtm_init(&rv_cpu_opt);
#endif

    /* Start engine. */
    engine_start();

    /* Exit vsimu */
    exit_vsimu();

    return is_exit_status_bad();
}
